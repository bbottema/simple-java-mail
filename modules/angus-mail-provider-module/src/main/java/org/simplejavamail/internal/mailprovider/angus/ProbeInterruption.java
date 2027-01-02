package org.simplejavamail.internal.mailprovider.angus;

import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider.ProbeControl;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter.Connector;
import org.simplejavamail.internal.util.ProbeSessionSetup;

import java.io.IOException;
import java.net.Socket;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** A settings callback can interrupt setup even when the probe never finishes constructing its transport. */
final class ProbeInterruption implements ProbeControl, AutoCloseable {
    private Thread owner = Thread.currentThread();
    private boolean interrupted;
    private boolean setupStopped;
    private int failedStatusChecks;
    private boolean failedSocketClose;
    private Connector connector;

    static ProbeInterruption attach(final Connector connector) {
        final var observation = new ProbeInterruption();
        observation.connector = connector;
        observation.observe();
        return observation;
    }

    @Override public boolean observe() {
        // A provider can invoke a hook on a different worker. Its flag belongs to that worker.
        final Thread current = Thread.currentThread();
        if (current != owner) {
            return false;
        }
        if (!interrupted && current.isInterrupted()) {
            interrupted = true;
            if (connector != null) {
                connector.reportInterruption();
            }
        }
        return interrupted;
    }

    @FunctionalInterface
    interface Callback<T, E extends Exception> {
        T invoke() throws E;
    }

    /** A pending reply or cleanup must still finish. Remember the flag before and after the callback. */
    <T, E extends Exception> T read(final Callback<T, E> lookup) throws E {
        observe();
        try {
            return lookup.invoke();
        } finally {
            observe();
        }
    }

    /** Required verification remembers an interrupt even when the next provider access consumes the flag. */
    <T> T readKey(final Supplier<T> lookup) {
        return read(lookup::get);
    }

    <T> T readOptionalKey(final Supplier<T> lookup) {
        return readWhileActive(lookup::get);
    }

    /** Optional details can stop between callbacks. Required verification and cleanup must still run. */
    <T, E extends Exception> T readWhileActive(final Callback<T, E> lookup) throws E {
        if (observe()) {
            throw new CancellationException("The connection check was interrupted.");
        }
        return read(lookup);
    }

    /** The managed probe and the Mailer agree on each intentional substitution before the write. */
    void replace(final Properties properties, final String key, final Object original, final Object replacement) {
        if (connector instanceof ProbeSessionSetup) {
            ((ProbeSessionSetup) connector).replacing(key, original, replacement);
        }
        read(() -> properties.put(key, replacement));
        if (read(() -> properties.get(key)) != replacement) {
            throw new IllegalStateException("The private probe Session could not install its diagnostic settings.");
        }
    }

    void verifySetup() {
        if (connector instanceof ProbeSessionSetup) {
            ((ProbeSessionSetup) connector).verifySetup();
        }
    }

    @Override public void requireActiveSetup() {
        if (observe()) {
            setupStopped = true;
            throw new CancellationException("The connection check was interrupted.");
        }
    }

    /** A provider may wrap the refusal or discard its cause entirely. Keep it separate from optional detail reads. */
    boolean stoppedSetup() {
        return setupStopped;
    }

    @Override public void reportSocketStatusFailure() {
        if (Thread.currentThread() == owner) { failedStatusChecks++; }
    }

    @Override public void reportSocketCloseFailure() {
        if (Thread.currentThread() == owner) { failedSocketClose = true; }
    }

    /** A SOCKS facade can rethrow a status error after successfully closing the physical socket. */
    void closeSocket(final Socket socket) throws IOException {
        final int previous = failedStatusChecks;
        try {
            socket.close();
        } catch (IOException | RuntimeException | Error failure) {
            if (previous == failedStatusChecks) { reportSocketCloseFailure(); }
            throw failure;
        }
    }

    boolean socketStatusFailed() { return failedStatusChecks != 0; }
    boolean socketCloseFailed() { return failedSocketClose; }

    void resetSocketFailures() {
        failedStatusChecks = 0;
        failedSocketClose = false;
    }

    @Override public void close() {
        owner = null;
        connector = null;
    }
}
