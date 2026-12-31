package org.simplejavamail.internal.clisupport.daemon;

import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.SocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/** Authenticated in-process daemon for admission and shutdown schedules. Hold the system properties resource lock. */
final class DaemonServerFixture implements AutoCloseable {
    private static final String INSTANCE = "execution-admission";
    private static final List<String> PROPERTY_NAMES = List.of(DaemonPaths.STATE_DIRECTORY_PROPERTY,
            DaemonPaths.FORCE_TCP_PROPERTY, "simplejavamail.cli.daemon.log-file", "log4j.configurationFile");
    private final Map<String, String> savedProperties = new LinkedHashMap<>();
    private final ExecutorService serverThread = Executors.newSingleThreadExecutor();
    private final ConcurrentLinkedQueue<PendingReply> observers = new ConcurrentLinkedQueue<>();
    final Path workingDirectory;
    private final Runnable releaseWork;
    final DaemonServer server;
    private final Future<Integer> serverResult;
    DaemonDiscovery discovery;

    DaemonServerFixture(final Path root, final Function<DaemonRequest, CliExecutionResult> commandExecutor,
            final Runnable releaseWork) throws Exception {
        this(root, commandExecutor, releaseWork, new RequestLedger());
    }

    DaemonServerFixture(final Path root, final Function<DaemonRequest, CliExecutionResult> commandExecutor,
            final Runnable releaseWork, final RequestLedger ledger) throws Exception {
        this(root, releaseWork, () -> new DaemonServer(INSTANCE, commandExecutor, ledger));
    }

    DaemonServerFixture(final Path root, final Function<DaemonRequest, CliExecutionResult> commandExecutor,
            final Runnable releaseWork, final DaemonShutdown shutdown, final DaemonMailerRegistry registry) throws Exception {
        this(root, releaseWork, () -> new DaemonServer(INSTANCE, commandExecutor, shutdown, registry));
    }

    private DaemonServerFixture(final Path root, final Runnable releaseWork, final Supplier<DaemonServer> create) throws Exception {
        this.workingDirectory = root.toAbsolutePath().normalize();
        this.releaseWork = releaseWork;
        PROPERTY_NAMES.forEach(name -> savedProperties.put(name, System.getProperty(name)));
        // A cold in-process logger must not retain a daemon file appender inside this fixture's temporary directory.
        System.setProperty("log4j.configurationFile", DaemonServerFixture.class.getResource("/log4j2.xml").toExternalForm());
        System.setProperty(DaemonPaths.STATE_DIRECTORY_PROPERTY, workingDirectory.toString());
        System.setProperty(DaemonPaths.FORCE_TCP_PROPERTY, "true");
        server = create.get();
        serverResult = serverThread.submit(server::run);
        try {
            final DaemonStateStore stateStore = new DaemonStateStore(DaemonPaths.forInstance(INSTANCE));
            final long limit = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (System.nanoTime() < limit) {
                if (serverResult.isDone()) { throw new IllegalStateException("Daemon startup returned " + serverResult.get()); }
                discovery = stateStore.read();
                if (discovery != null) {
                    try (PendingReply ready = control(DaemonOperation.READY)) {
                        if (ready.await().category() == CliExitCode.SUCCESS) { return; }
                    }
                }
                Thread.sleep(10);
            }
            throw new IllegalStateException("Daemon fixture did not become ready");
        } catch (Exception | Error failure) {
            close();
            throw failure;
        }
    }

    DaemonRequest request(final UUID id, final String argument) {
        return new DaemonRequest(DaemonOperation.EXECUTE, discovery.sessionId(), id, Instant.now(), workingDirectory, List.of(argument));
    }

    PendingReply execute(final UUID id, final String argument) throws IOException {
        return open(request(id, argument), discovery.authenticationSecret());
    }

    private PendingReply control(final DaemonOperation operation) throws IOException {
        return open(new DaemonRequest(operation, discovery.sessionId(), UUID.randomUUID(), Instant.now(), workingDirectory, List.of()),
                discovery.authenticationSecret());
    }

    PendingReply open(final DaemonRequest request, final byte[] secret) throws IOException {
        final SocketChannel channel = LocalDaemonTransport.connect(discovery.endpoint());
        try (DaemonIoDeadline ignored = DaemonIoDeadline.after(channel, Duration.ofSeconds(5))) {
            DaemonProtocol.writeRequest(channel, request, secret);
            final PendingReply reply = new PendingReply(channel, discovery, request.requestId());
            observers.add(reply);
            return reply;
        } catch (IOException | RuntimeException | Error failure) {
            channel.close();
            throw failure;
        }
    }

    PendingReply prepare(final DaemonRequest request) throws IOException {
        final PendingReply reply = new PendingReply(LocalDaemonTransport.connect(discovery.endpoint()), discovery, request.requestId());
        observers.add(reply);
        return reply;
    }

    void writePrepared(final PendingReply reply, final DaemonRequest request) throws IOException {
        try (DaemonIoDeadline ignored = DaemonIoDeadline.after(reply.channel(), Duration.ofSeconds(5))) {
            DaemonProtocol.writeRequest(reply.channel(), request, discovery.authenticationSecret());
        }
    }

    void awaitAcceptedChannels(final List<PendingReply> replies) throws Exception {
        final Set<SocketAddress> expected = new HashSet<>();
        for (PendingReply reply : replies) { expected.add(reply.channel().getLocalAddress()); }
        final Set<?> tracked = privateField(server, "openConnections", Set.class);
        final long limit = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < limit) {
            final Set<SocketAddress> accepted = new HashSet<>();
            for (Object connection : tracked) {
                try { accepted.add(((SocketChannel) connection).getRemoteAddress()); }
                catch (IOException ignored) { /* Another completed control channel may retire during this snapshot. */ }
            }
            if (accepted.containsAll(expected)) { return; }
            Thread.sleep(5);
        }
        throw new AssertionError("The daemon did not accept every prepared race channel");
    }

    String status() throws IOException {
        try (PendingReply reply = control(DaemonOperation.STATUS)) {
            final DaemonResponse response = reply.await();
            assertThat(response.category()).isEqualTo(CliExitCode.SUCCESS);
            return response.stdout();
        }
    }

    void awaitStatus(final Predicate<String> condition) throws Exception {
        final long limit = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        String last;
        do {
            last = status();
            if (condition.test(last)) { return; }
            Thread.sleep(10);
        } while (System.nanoTime() < limit);
        throw new AssertionError("Daemon did not reach the expected status:\n" + last);
    }

    DaemonResponse stop() throws IOException {
        try (PendingReply reply = control(DaemonOperation.STOP)) { return reply.await(); }
    }

    int awaitStopped() throws Exception {
        return serverResult.get(10, TimeUnit.SECONDS);
    }

    @Override public void close() throws Exception {
        releaseWork.run();
        try {
            if (!serverResult.isDone() && discovery != null) {
                try { stop(); } catch (IOException ignored) { /* Cleanup still waits for or retires the owned server thread. */ }
            }
            serverResult.get(12, TimeUnit.SECONDS);
        } finally {
            for (PendingReply observer : observers) {
                try { observer.close(); } catch (IOException ignored) { /* Retire the other observers as well. */ }
            }
            serverThread.shutdownNow();
            serverThread.awaitTermination(2, TimeUnit.SECONDS);
            savedProperties.forEach((name, value) -> {
                if (value == null) { System.clearProperty(name); } else { System.setProperty(name, value); }
            });
        }
    }

    static int value(final String status, final String key) {
        return status.lines().filter(line -> line.startsWith(key + "="))
                .mapToInt(line -> Integer.parseInt(line.substring(key.length() + 1))).findFirst().orElse(-1);
    }

    static <T> T privateField(final DaemonServer server, final String name, final Class<T> type) throws ReflectiveOperationException {
        final Field field = DaemonServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(server));
    }

    record PendingReply(SocketChannel channel, DaemonDiscovery discovery, UUID requestId) implements AutoCloseable {
        DaemonResponse await() throws IOException {
            try (DaemonIoDeadline ignored = DaemonIoDeadline.after(channel, Duration.ofSeconds(10))) {
                return DaemonProtocol.readResponse(channel, discovery.sessionId(), requestId, discovery.authenticationSecret());
            }
        }

        @Override public void close() throws IOException { channel.close(); }
    }
}
