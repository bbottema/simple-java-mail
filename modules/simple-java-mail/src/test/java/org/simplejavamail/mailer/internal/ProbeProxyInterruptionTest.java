package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import javax.net.SocketFactory;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Separate the TCP connection to the proxy, its request to reach A and the next visit to B. */
@Timeout(25)
class ProbeProxyInterruptionTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final ConnectionPoolConfig COLD = ConnectionPoolConfig.builder().withCoreSize(0).build();
    private static final Email INVOICE = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();

    enum Stop { NONE, METHOD, ANONYMOUS, LOGIN, CONNECT, TIMEOUT_GETTER, CONNECT_RETURN, CONNECT_FAILURE, HIDDEN }

    @Test
    void directProbeRestoresAnInterruptedFailureAndTheNextWorkerCheckStartsClean() throws Exception {
        final var executor = new ProbeWorker();
        final var factory = mock(SocketFactory.class);
        final var physical = new ApplicationSocket(Stop.CONNECT_FAILURE);
        when(factory.createSocket()).thenReturn(physical);
        final var settings = new Properties();
        settings.put("mail.smtp.socketFactory.transport", factory);
        final var shared = AsyncExecutionConfig.builder().withExecutorService(executor).build();
        try (var healthy = new RecordingSmtpServer();
             var second = MAIL.mailerBuilder(ProbeSessionTest.session(healthy, new Properties())).withAsyncExecutionConfig(shared)
                     .withConnectionPoolConfig(COLD).buildMailer();
             var first = MAIL.mailerBuilder().withSMTPServer("127.0.0.1", 25).withAsyncExecutionConfig(shared)
                     .withProxyConfig(SocksProxyConfig.builder().withHost("127.0.0.1").withPort(1080)
                             .withUsername("demo").withPassword("synthetic").build())
                     .withProperties(settings).withConnectionPoolConfig(COLD).buildMailer()) {
            final var result = await(first.async().probe().recipients(INVOICE), "direct check");
            assertThat(await(executor.restored, "direct check returned")).isTrue();
            assertThat(result.getConnectionReport().getFailurePhase()).isEqualTo(SmtpConnectionPhase.CONNECT);
            assertThat(result.getRecipientResults().get(0).getRcptStatus())
                    .isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
            assertThat(physical.closes).isOne();
            final Thread originalWorker = executor.owner;
            assertThat(await(second.async().probe().connection(), "next check").isSuccessful()).isTrue();
            assertThat(executor.owner).isSameAs(originalWorker);
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
            physical.close();
        }
    }

    enum Disposal { NORMAL, BEFORE_RELEASE, AFTER_RELEASE }

    static Stream<Arguments> loginDisposals() {
        final var trials = Stream.<Arguments>builder();
        for (boolean refused : new boolean[]{true, false}) {
            for (boolean stop : new boolean[]{true, false}) {
                if (!refused && !stop) { continue; }
                for (Disposal disposal : Disposal.values()) {
                    for (boolean lookup : new boolean[]{false, true}) {
                        trials.add(Arguments.of(refused, stop, disposal, lookup, false));
                        trials.add(Arguments.of(refused, stop, disposal, lookup, true));
                    }
                }
            }
        }
        return trials.build();
    }

    @ParameterizedTest
    @MethodSource("loginDisposals")
    void theProxyFailureAndThePhysicalCloseHaveSeparateEvidence(final boolean refused, final boolean stop,
            final Disposal disposal, final boolean failedLookup, final boolean asyncRecipients) throws Exception {
        final var executor = new ProbeWorker();
        final var physical = new LoginSocket(stop, failedLookup, disposal);
        final var factory = mock(SocketFactory.class);
        when(factory.createSocket()).thenReturn(physical);
        final var settings = new Properties();
        settings.put("mail.smtp.socketFactory.transport", factory);
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var b = new RecordingSmtpServer();
             var next = MAIL.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer();
             var first = viaProxy(listener, executor, settings, next)) {
            final var proxy = new FutureTask<>(() -> loginOnly(listener, refused));
            new Thread(proxy, "probe login and disposal").start();
            try {
                final var report = executor.inspect(first, asyncRecipients, asyncRecipients);
                assertThat(await(executor.restored, "check returned")).isEqualTo(stop);
                assertThat(report.isInterrupted()).isEqualTo(stop);
                assertThat(report.isSuccessful()).isFalse();
                assertThat(b.connectionCount()).isEqualTo(stop ? 0 : 1);
                assertThat(physical.replyBytes).isEqualTo(4);
                assertThat(physical.consumed).isEqualTo(stop);
                assertThat(physical.lookupThrew).isEqualTo(failedLookup);
                assertThat(physical.closes).isOne();
                assertThat(physical.released()).as("before fixture recovery").isEqualTo(disposal != Disposal.BEFORE_RELEASE);
                if (physical.released()) {
                    assertThat(await(proxy, "EOF before recovery")).isEqualTo(-1);
                }
                final var result = report.getRoutes().get(0).getResult().orElseThrow();
                final var connection = asyncRecipients ? ((SmtpRecipientProbeReport) result).getConnectionReport()
                        : (SmtpConnectionReport) result;
                assertThat(connection.isInterrupted()).as("proxy setup").isEqualTo(stop);
                if (asyncRecipients) {
                    assertThat(((SmtpRecipientProbeReport) result).isInterrupted()).isEqualTo(stop);
                }
                checkDisposal(connection, refused, failedLookup, disposal != Disposal.NORMAL);
                assertThat(result.toString().split("interrupted", -1)).hasSize(stop ? 2 : 1);
            } finally {
                // A failed call does not say whether the underlying socket was released.
                physical.recover();
                assertThat(await(proxy, "no CONNECT before EOF")).isEqualTo(-1);
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
            physical.recover();
        }
    }

    private static void checkDisposal(final SmtpConnectionReport report, final boolean refused,
            final boolean failedLookup, final boolean failedClose) {
        assertThat(report.getFailurePhase()).isEqualTo(refused ? SmtpConnectionPhase.CONNECT
                : failedClose ? SmtpConnectionPhase.CLOSE : null);
        assertThat(report.getWarnings()).filteredOn(note -> note.contains("socket status")).hasSize(failedLookup ? 1 : 0);
        final var closing = assertThat(report.getWarnings()).filteredOn(note -> note.contains("Closing"));
        if (failedClose && refused) {
            // Only the test socket knows whether it was released. The probe saw close throw in both cases.
            closing.singleElement().asString().contains("unknown");
        } else {
            closing.isEmpty();
            if (failedClose) {
                assertThat(report.getFailureDescription()).contains("close", "unknown");
            }
        }
        assertThat(report.toString()).doesNotContain("private", "synthetic");
    }

    private static int loginOnly(final ServerSocket listener, final boolean refused) throws Exception {
        listener.setSoTimeout(7000);
        try (var peer = listener.accept()) {
            peer.setSoTimeout(7000);
            final var input = new DataInputStream(peer.getInputStream());
            final var output = peer.getOutputStream();
            assertThat(input.readNBytes(4)).containsExactly(5, 2, 0, 2);
            output.write(new byte[]{5, 2});
            assertThat(input.readUnsignedByte()).isOne();
            input.readFully(new byte[input.readUnsignedByte()]);
            input.readFully(new byte[input.readUnsignedByte()]);
            output.write(new byte[]{1, (byte) (refused ? 1 : 0)});
            return input.read();
        }
    }

    private static final class LoginSocket extends Socket {
        private final boolean signal;
        private final boolean failLookup;
        private final Disposal disposal;
        int replyBytes;
        int closes;
        boolean lookupThrew;
        boolean consumed;

        LoginSocket(final boolean signal, final boolean failLookup, final Disposal disposal) {
            this.signal = signal;
            this.failLookup = failLookup;
            this.disposal = disposal;
        }

        @Override public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override public int read() throws IOException {
                    final int value = super.read();
                    if (value != -1) { replyBytes++; }
                    if (signal && replyBytes == 3) { Thread.currentThread().interrupt(); }
                    if (replyBytes == 4) { consumed = Thread.interrupted(); }
                    return value;
                }
            };
        }

        @Override public boolean isClosed() {
            if (failLookup && replyBytes == 4 && !lookupThrew) {
                lookupThrew = true;
                throw new IllegalStateException("private status");
            }
            return super.isClosed();
        }

        @Override public void close() throws IOException {
            closes++;
            if (disposal == Disposal.BEFORE_RELEASE) { throw new IOException("private before release"); }
            super.close();
            if (disposal == Disposal.AFTER_RELEASE) { throw new IOException("private after release"); }
        }

        boolean released() { return super.isClosed(); }
        void recover() throws IOException { if (!released()) { super.close(); } }
    }

    @ParameterizedTest
    @CsvSource({"1,false,false", "1,false,true", "2,false,false", "2,false,true", "2,true,false", "2,true,true"})
    void anInterruptedFactoryRetainsTheCurrentOwnersCleanup(final int stopAt, final boolean failedLookup,
            final boolean failedClose) throws Exception {
        final var executor = new ProbeWorker();
        final var socket = new Socket() {
            int checks;
            int closes;
            boolean lookupThrew;
            @Override public boolean isConnected() {
                if (++checks == stopAt) { Thread.currentThread().interrupt(); }
                return false;
            }
            @Override public boolean isClosed() {
                if (failedLookup && checks == stopAt && !lookupThrew) {
                    lookupThrew = true;
                    throw new IllegalStateException("private status");
                }
                return super.isClosed();
            }
            @Override public void connect(final SocketAddress target, final int timeout) {
                throw new AssertionError("unexpected physical connection");
            }
            @Override public void close() throws IOException {
                closes++;
                Thread.interrupted();
                super.close();
                if (failedClose) { throw new IOException("private close"); }
            }
        };
        final var settings = new Properties();
        final var factory = mock(SocketFactory.class);
        when(factory.createSocket()).thenReturn(socket);
        settings.put("mail.smtp.socketFactory.transport", factory);
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var b = new RecordingSmtpServer();
             var next = MAIL.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer();
             var first = viaProxy(listener, executor, settings, next)) {
            final var report = await(first.async().probe().connection(), "stopped socket creation");
            assertThat(await(executor.restored, "probe returned")).isTrue();
            assertThat(socket.closes).isOne();
            assertThat(socket.lookupThrew).isEqualTo(failedLookup);
            assertThat(report.toString()).containsOnlyOnce("interrupted");
            checkDisposal(report, false, failedLookup, failedClose);
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    static Stream<Arguments> checks() {
        return Arrays.stream(Stop.values()).flatMap(stop -> Stream.of(false, true).flatMap(async ->
                Stream.of(Arguments.of(stop, async, false), Arguments.of(stop, async, true))));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void aThrowingDisposalLookupStillClosesTheProxyAfterLogin(final boolean async, final boolean recipients) throws Exception {
        final var executor = new ProbeWorker();
        final var socket = new Socket() {
            int replyBytes;
            int failures;
            int closes;
            @Override public InputStream getInputStream() throws IOException {
                return new FilterInputStream(super.getInputStream()) {
                    @Override public int read() throws IOException {
                        final int value = super.read();
                        if (value != -1) { replyBytes++; }
                        return value;
                    }
                };
            }
            @Override public boolean isClosed() {
                // Earlier status checks while installing the second byte's read timeout must still succeed.
                if (replyBytes == 4 && Thread.interrupted()) {
                    failures++;
                    throw new CancellationException("status unavailable");
                }
                return super.isClosed();
            }
            @Override public void close() throws IOException {
                closes++;
                super.close();
            }
        };
        final var factory = mock(SocketFactory.class);
        when(factory.createSocket()).thenReturn(socket);
        final var settings = new Properties();
        settings.put("mail.smtp.socketFactory.transport", factory);
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var b = new RecordingSmtpServer();
             var next = MAIL.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer();
             var first = viaProxy(listener, executor, settings, next)) {
            final var proxy = new FutureTask<>(() -> serve(listener, executor, Stop.LOGIN));
            new Thread(proxy, "probe proxy login").start();
            try {
                final var report = executor.inspect(first, async, recipients);
                assertThat(await(executor.restored, "probe returned")).isTrue();
                assertThat(report.isInterrupted()).isTrue();
                assertThat(report.isSuccessful()).isFalse();
                final var result = report.getRoutes().get(0).getResult().orElseThrow();
                final var connection = recipients ? ((SmtpRecipientProbeReport) result).getConnectionReport() : (SmtpConnectionReport) result;
                assertThat(connection.getFailurePhase()).isNull();
                assertThat(report.getRoutes().get(1).getResult()).isEmpty();
                assertThat(b.connectionCount()).isZero();
                assertThat(socket.replyBytes).isEqualTo(4);
                assertThat(socket.failures).isOne();
                assertThat(socket.closes).as("physical close attempts before recovery").isOne();
                assertThat(socket.isClosed()).isTrue();
                assertThat(await(proxy, "EOF after login")).isEqualTo(Stop.LOGIN);
            } finally {
                if (!socket.isClosed()) { socket.close(); }
                await(proxy, "proxy finished");
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    private static Mailer viaProxy(final ServerSocket listener, final ProbeWorker executor,
            final Properties properties, final Mailer next) {
        return MAIL.mailerBuilder().withSMTPServer("127.0.0.1", 25)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                .withProxyConfig(SocksProxyConfig.builder().withHost(listener.getInetAddress().getHostAddress())
                        .withPort(listener.getLocalPort()).withUsername("demo").withPassword("synthetic").build())
                .withProperties(properties).withProperty("mail.smtp.connectiontimeout", "5000")
                .withConnectionPoolConfig(COLD).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer();
    }

    @ParameterizedTest
    @MethodSource("checks")
    void onlyAnActiveProbeCanAskForTheNextStep(final Stop stop, final boolean async, final boolean recipients) throws Exception {
        final var executor = new ProbeWorker();
        final var socket = new ApplicationSocket(stop);
        final boolean custom = stop == Stop.TIMEOUT_GETTER || stop == Stop.CONNECT_RETURN || stop == Stop.CONNECT_FAILURE || stop == Stop.HIDDEN;
        final boolean interrupted = stop != Stop.NONE && stop != Stop.HIDDEN;
        final var properties = new Properties();
        if (custom) {
            final var factory = mock(SocketFactory.class);
            when(factory.createSocket()).thenReturn(socket);
            properties.put("mail.smtp.socketFactory.transport", factory);
        }
        try (var listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             var b = new RecordingSmtpServer();
             var next = MAIL.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer();
             var first = viaProxy(listener, executor, properties, next)) {
            final var proxy = new FutureTask<>(() -> serve(listener, executor, stop));
            if (!custom) {
                new Thread(proxy, "probe proxy").start();
            }
            final var report = executor.inspect(first, async, recipients);
            if (custom) {
                assertThat(socket.connects).isEqualTo(stop == Stop.TIMEOUT_GETTER ? 0 : 1);
                assertThat(socket.streamRequests).isZero();
                assertThat(socket.closes).isOne();
            } else {
                assertThat(await(proxy, "last proxy request")).as("last proxy exchange").isEqualTo(stop);
            }
            assertThat(b.connectionCount()).isEqualTo(interrupted ? 0 : 1);
            assertThat(b.commands().contains("RCPT TO:<buyer@example.org>")).isEqualTo(recipients && !interrupted);
            assertThat(b.messages()).isEmpty();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isInterrupted()).isEqualTo(interrupted);
            assertThat(report.getRoutes()).hasSize(2);
            assertThat(report.getRoutes().get(1).getResult().isEmpty()).isEqualTo(interrupted);
            assertThat(await(executor.restored, "probe returned")).isEqualTo(interrupted);
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
            socket.close();
        }
    }

    /** Hold each response until the client is reading it. A later request is observable even if SMTP never starts. */
    private static Stop serve(final ServerSocket listener, final ProbeWorker executor, final Stop stop) throws Exception {
        listener.setSoTimeout(8000);
        try (Socket client = listener.accept()) {
            client.setSoTimeout(8000);
            final var in = new DataInputStream(client.getInputStream());
            final var out = client.getOutputStream();
            assertThat(in.readNBytes(4)).containsExactly(5, 2, 0, 2);
            if (stop == Stop.METHOD || stop == Stop.ANONYMOUS) {
                executor.interruptPendingRead("read2Bytes");
                out.write(new byte[]{5, (byte) (stop == Stop.METHOD ? 2 : 0)});
                if (in.read() != -1) {
                    return stop == Stop.METHOD ? Stop.LOGIN : Stop.CONNECT;
                }
                return stop;
            }
            out.write(new byte[]{5, 2});
            assertThat(in.readUnsignedByte()).isOne();
            in.readFully(new byte[in.readUnsignedByte()]);
            in.readFully(new byte[in.readUnsignedByte()]);
            if (stop == Stop.LOGIN) {
                executor.interruptPendingRead("read2Bytes");
            }
            out.write(new byte[]{1, 0});
            if (stop == Stop.LOGIN) {
                return in.read() == -1 ? Stop.LOGIN : Stop.CONNECT;
            }
            assertThat(in.readNBytes(10)).containsExactly(5, 1, 0, 1, 127, 0, 0, 1, 0, 25);
            if (stop == Stop.CONNECT) {
                executor.interruptPendingRead("readReplyByte");
            }
            // Refuse the request. The failure alone must allow a visit to B.
            out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
            assertThat(in.read()).isEqualTo(-1);
            return stop == Stop.CONNECT ? Stop.CONNECT : Stop.NONE;
        }
    }

    private static final class ProbeWorker extends ThreadPoolExecutor {
        private final CompletableFuture<Boolean> restored = new CompletableFuture<>();
        private volatile Thread owner;

        ProbeWorker() {
            super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        @Override protected void beforeExecute(final Thread thread, final Runnable task) {
            owner = thread;
        }

        @Override protected void afterExecute(final Runnable task, final Throwable failure) {
            restored.complete(Thread.currentThread().isInterrupted());
        }

        private void interruptPendingRead(final String method) throws InterruptedException {
            ReplayBarrier.awaitState(() -> Arrays.stream(owner.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals(method) && frame.getClassName().contains(".socks5client.")), method);
            owner.interrupt();
        }

        private MailRouteReport<?> inspect(final Mailer mailer, final boolean async, final boolean recipients) throws Exception {
            if (async) {
                final var check = mailer.async().probe().allRoutes();
                return recipients ? await(check.recipients(INVOICE), "recipient check") : await(check.connection(), "connection check");
            }
            owner = Thread.currentThread();
            try {
                final var check = mailer.sync().probe().allRoutes();
                return recipients ? check.recipients(INVOICE) : check.connection();
            } finally {
                restored.complete(Thread.interrupted());
            }
        }
    }

    /** Each callback can consume the previous callback's stop. No physical network access is needed for these cases. */
    private static final class ApplicationSocket extends Socket {
        private final Stop stop;
        private int connects;
        private int streamRequests;
        private int closes;

        ApplicationSocket(final Stop stop) {
            this.stop = stop;
        }

        @Override public int getSoTimeout() throws SocketException {
            final int timeout = super.getSoTimeout();
            if (stop == Stop.TIMEOUT_GETTER) {
                Thread.currentThread().interrupt();
            }
            return timeout;
        }

        @Override public void connect(final SocketAddress target, final int timeout) throws IOException {
            connects++;
            Thread.interrupted();
            if (stop != Stop.TIMEOUT_GETTER) {
                Thread.currentThread().interrupt();
            }
            if (stop == Stop.HIDDEN) {
                Thread.interrupted();
            }
            if (stop != Stop.CONNECT_RETURN) {
                throw new IOException("local setup failed");
            }
        }

        @Override public OutputStream getOutputStream() throws IOException {
            streamRequests++;
            Thread.interrupted();
            throw new IOException("unexpected stream request");
        }

        @Override public void close() throws IOException {
            if (!isClosed()) {
                closes++;
                Thread.interrupted();
            }
            super.close();
        }
    }
}
