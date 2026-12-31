package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;

import javax.net.SocketFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProbeSocketHandoffTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyASameProbeRetryRetainsAWarningFromTheEarlierAttempt(final boolean retry) throws Exception {
        final var properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.localhost", "probe.example.test");
        properties.setProperty("mail.smtp.socketFactory.fallback", "false");
        final var physical = mock(SocketFactory.class);
        final var failed = mock(Socket.class);
        when(failed.isConnected()).thenThrow(new IllegalStateException("private setup"));
        doThrow(new IOException("private close")).when(failed).close();
        final var healthy = mock(Socket.class);
        when(healthy.getInputStream()).thenReturn(new ByteArrayInputStream(
                "220 ready\r\n250 localhost\r\n221 bye\r\n".getBytes(US_ASCII)));
        final var sent = new ByteArrayOutputStream();
        when(healthy.getOutputStream()).thenReturn(sent);
        when(physical.createSocket()).thenReturn(failed, healthy);
        properties.put("mail.smtp.socketFactory.transport", physical);
        final var shared = new AngusSocketFactory(properties, "mail.smtp", (socket, control) -> socket);
        properties.put("mail.smtp.socketFactory.transport", shared);
        final var adapter = new AngusSmtpConnectionProbeAdapter();
        final SmtpConnectionProbeAdapter.Connector connect = transport -> transport.connect("127.0.0.1", 25, null, null);
        if (!retry) {
            final var report = adapter.probe(Session.getInstance((Properties) properties.clone()), false, connect);
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.CONNECT);
            assertThat(report.getWarnings()).singleElement().asString().contains("Closing");
        }
        final var report = adapter.probe(Session.getInstance((Properties) properties.clone()), false, transport -> {
            // Only this connector elects to reconnect. The diagnostic must not create another attempt itself.
            if (retry) { assertThat(catchThrowable(() -> connect.connect(transport))).isNotNull(); }
            connect.connect(transport);
        });
        verify(failed).close();
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.getFailurePhase()).isNull();
        assertThat(report.getWarnings()).hasSize(retry ? 1 : 0);
        if (retry) { assertThat(report.getWarnings().get(0)).contains("Closing", "earlier"); }
        assertThat(report.toString()).doesNotContain("private");
        assertThat(sent.toString(US_ASCII)).isEqualTo("EHLO probe.example.test\r\nQUIT\r\n");
    }

    @Test
    void aStatusProblemDuringFinalCleanupDoesNotClaimTheCloseFailed() throws Exception {
        final var physical = mock(SocketFactory.class);
        final var raw = mock(Socket.class);
        final var wrapper = mock(Socket.class);
        when(physical.createSocket()).thenReturn(raw);
        when(wrapper.getInputStream()).thenReturn(new ByteArrayInputStream(
                "220 ready\r\n250 localhost\r\n221 bye\r\n".getBytes(US_ASCII)));
        when(wrapper.getOutputStream()).thenReturn(new ByteArrayOutputStream());
        final var properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.localhost", "probe.example.test");
        properties.put("mail.smtp.socketFactory.transport", physical);
        final var shared = new AngusSocketFactory(properties, "mail.smtp", (socket, control) -> {
            doAnswer(call -> {
                control.reportSocketStatusFailure();
                socket.close();
                throw new IllegalStateException("private status");
            }).doNothing().when(wrapper).close();
            return wrapper;
        });
        properties.put("mail.smtp.socketFactory.transport", shared);
        final var report = new AngusSmtpConnectionProbeAdapter().probe(Session.getInstance(properties), false,
                transport -> transport.connect("127.0.0.1", 25, null, null));
        verify(raw).close();
        assertThat(report.isConnected()).isTrue();
        assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.CLOSE);
        assertThat(report.getFailureDescription()).contains("socket status").doesNotContain("private", "close");
        assertThat(report.getWarnings()).isEmpty();
    }

    @Test
    void aLateDisposalCannotReenterTheDetachedProbe() throws Exception {
        final var connector = mock(SmtpConnectionProbeAdapter.Connector.class);
        final var stop = ProbeInterruption.attach(connector);
        stop.close();
        final var socket = mock(Socket.class);
        final var failure = new IOException("late close");
        doThrow(failure).when(socket).close();
        try {
            Thread.currentThread().interrupt();
            stop.reportSocketStatusFailure();
            assertThat(catchThrowable(() -> stop.closeSocket(socket))).isSameAs(failure);
            assertThat(stop.observe()).isFalse();
        } finally {
            Thread.interrupted();
        }
        verify(socket).close();
        verifyNoInteractions(connector);
        assertThat(stop.socketCloseFailed()).isFalse();
        assertThat(stop.socketStatusFailed()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "false,true,true", "true,false,false", "true,true,false", "true,true,true"})
    void aFailedHandoffReportsOnlyTheDisposalItOwns(final boolean wrapped, final boolean failedClose,
            final boolean sameCause) throws Exception {
        final var properties = new Properties();
        final var factory = mock(SocketFactory.class);
        final var raw = mock(Socket.class);
        final var wrapper = mock(Socket.class);
        when(factory.createSocket()).thenReturn(raw);
        properties.put("mail.smtp.socketFactory.transport", factory);
        final var setup = new IOException("private setup failure");
        final var unrelated = new IOException("private unrelated close failure");
        setup.addSuppressed(unrelated);
        final var disposal = sameCause ? setup : new IOException("private disposal failure");
        if (failedClose) { doThrow(disposal).when(wrapped ? wrapper : raw).close(); }
        final var shared = new AngusSocketFactory(properties, "mail.smtp", (socket, control) -> {
            if (!wrapped) { throw setup; }
            return wrapper;
        });
        try (var stop = new ProbeInterruption()) {
            final var probe = shared.forProbe((Properties) properties.clone(), stop);
            final var previous = probe.bind(socket -> { throw setup; });
            try {
                assertThat(catchThrowable(probe::createSocket)).isSameAs(setup);
            } finally {
                probe.restore(previous);
            }
            verify(wrapped ? wrapper : raw).close();
            verify(wrapped ? raw : wrapper, never()).close();
            assertThat(setup.getSuppressed()).containsExactly(failedClose && !sameCause
                    ? new Throwable[]{unrelated, disposal} : new Throwable[]{unrelated});
            checkSetupReport(stop, setup, SmtpConnectionPhase.CONNECT, failedClose);
        }
    }

    /** A failed transfer can precede transport ownership. Its report still belongs to the same probe. */
    static void checkSetupReport(final ProbeInterruption observation, final Throwable failure,
            final SmtpConnectionPhase phase, final boolean failedClose) {
        final var transport = new AngusProbeTransport(Session.getInstance(new Properties()), "smtp", false, observation);
        transport.recordFailure(failure);
        transport.closeProbe();
        final var report = transport.report();
        assertThat(report.getFailurePhase()).isEqualTo(phase);
        assertThat(report.getWarnings()).filteredOn(note -> note.contains("Closing"))
                .hasSize(failedClose && phase != SmtpConnectionPhase.CLOSE ? 1 : 0);
        assertThat(report.toString()).doesNotContain("private", "callback failure", "factory failed");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyAnOrdinarySendTransfersThePhysicalSocketBeforeWrapping(final boolean probe) throws Exception {
        final var properties = new Properties();
        final var delegate = mock(SocketFactory.class);
        final var raw = mock(Socket.class);
        final var facade = mock(Socket.class);
        final var tracker = mock(AngusSocketFactory.SocketTracker.class);
        properties.put("mail.smtp.socketFactory.transport", delegate);
        when(delegate.createSocket()).thenReturn(raw);
        final var shared = new AngusSocketFactory(properties, "mail.smtp", (socket, control) -> {
            assertThat(socket).isSameAs(raw);
            assertThat(control != null).isEqualTo(probe);
            if (probe) {
                verifyNoInteractions(tracker);
            } else {
                verify(tracker).track(raw);
            }
            return facade;
        });
        try (var stop = new ProbeInterruption()) {
            final var factory = probe ? shared.forProbe((Properties) properties.clone(), stop) : shared;
            final var previous = factory.bind(tracker);
            try (var returned = factory.createSocket()) {
                assertThat(returned).isSameAs(facade);
            } finally {
                factory.restore(previous);
            }
        }
        final var order = inOrder(tracker, facade);
        order.verify(tracker).track(probe ? facade : raw);
        order.verify(facade).close();
        verify(tracker, never()).track(probe ? raw : facade);
        verify(raw, never()).close();
    }

    @Test
    void aDifferentThreadsInterruptCannotStopThisInspection() throws Exception {
        final var connector = mock(SmtpConnectionProbeAdapter.Connector.class);
        try (var stop = ProbeInterruption.attach(connector)) {
            final var unrelated = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                return stop.observe();
            });
            new Thread(unrelated).start();
            assertThat(unrelated.get(5, SECONDS)).isFalse();
            assertThat(stop.observe()).isFalse();
            verifyNoInteractions(connector);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"selection", "closed", "invalid", "wrapping", "failed"})
    void noSocketEscapesAnInterruptedHandoff(final String stage) throws Exception {
        final var properties = new Properties();
        final var delegate = mock(SocketFactory.class);
        final var raw = mock(Socket.class);
        final var facade = mock(Socket.class);
        final var failure = new IOException("wrapping failed");
        final var connector = mock(SmtpConnectionProbeAdapter.Connector.class);
        when(delegate.createSocket()).thenAnswer(call -> {
            Thread.interrupted();
            return raw;
        });
        if (stage.equals("selection")) {
            properties.setProperty("mail.smtp.socketFactory.transport.class", SelectingFactory.class.getName());
        } else {
            properties.put("mail.smtp.socketFactory.transport", delegate);
        }
        when(raw.isClosed()).thenAnswer(call -> {
            if (stage.equals("closed")) { Thread.currentThread().interrupt(); }
            return false;
        });
        when(raw.isConnected()).thenAnswer(call -> {
            Thread.interrupted();
            if (stage.equals("invalid")) { Thread.currentThread().interrupt(); }
            return stage.equals("invalid");
        });
        doAnswer(call -> { Thread.interrupted(); return null; }).when(raw).close();
        doAnswer(call -> { Thread.interrupted(); return null; }).when(facade).close();
        final var shared = new AngusSocketFactory(properties, "mail.smtp", (socket, control) -> {
            if (stage.equals("failed") || stage.equals("wrapping")) { Thread.currentThread().interrupt(); }
            if (stage.equals("failed")) { throw failure; }
            return facade;
        });
        final var tracker = mock(AngusSocketFactory.SocketTracker.class);
        final Throwable thrown;
        try (var stop = ProbeInterruption.attach(connector)) {
            final var probe = shared.forProbe((Properties) properties.clone(), stop);
            probe.bind(tracker);
            SelectingFactory.current.set(delegate);
            try {
                thrown = catchThrowable(probe::createSocket);
            } finally {
                probe.restore(null);
                SelectingFactory.current.remove();
                Thread.interrupted();
            }
            verify(connector).reportInterruption();
            assertThat(stop.observe()).isTrue();
        }
        verifyNoInteractions(tracker);
        if (stage.equals("failed")) {
            assertThat(thrown).isSameAs(failure);
        } else if (stage.equals("invalid")) {
            assertThat(thrown).isInstanceOf(IOException.class).hasMessageContaining("unconnected");
        } else {
            assertThat(thrown).isInstanceOf(CancellationException.class);
        }
        if (stage.equals("selection")) {
            verify(delegate, never()).createSocket();
            verify(raw, never()).close();
        } else if (stage.equals("wrapping")) {
            verify(facade).close();
            verify(raw, never()).close();
        } else {
            verify(raw).close();
            verify(facade, never()).close();
        }
    }

    public abstract static class SelectingFactory extends SocketFactory {
        private static final ThreadLocal<SocketFactory> current = new ThreadLocal<>();

        public static SocketFactory getDefault() {
            Thread.currentThread().interrupt();
            return current.get();
        }
    }
}
