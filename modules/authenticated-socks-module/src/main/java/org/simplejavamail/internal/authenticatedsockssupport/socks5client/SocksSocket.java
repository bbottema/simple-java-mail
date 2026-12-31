package org.simplejavamail.internal.authenticatedsockssupport.socks5client;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider.ProbeControl;
import org.simplejavamail.api.mailer.config.ProxyConfig;

import javax.net.ssl.SSLSocket;
import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketOption;
import java.net.SocketTimeoutException;
import java.nio.channels.SocketChannel;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;

/** A logical destination socket over the supplied, directly connected SOCKS physical socket. */
public final class SocksSocket extends Socket {
    private final Socket physical;
    private final InetSocketAddress proxyAddress;
    private final ProxyCredentials credentials;
    @Nullable private final ProbeControl probe;
    private final Object state = new Object();
    private volatile InetSocketAddress destination;
    private volatile boolean connected;
    private volatile boolean connecting;
    private volatile boolean closed;

    /** Captures immutable facts only; neither creating this capability nor wrapping resolves or connects a socket. */
    public static AuthenticatedSocksSocketProvider providerFor(final ProxyConfig config) {
        requireNonNull(config, "proxyConfig");
        final String host = requireNonNull(config.getRemoteProxyHost(), "remoteProxyHost");
        final int port = requireNonNull(config.getRemoteProxyPort(), "remoteProxyPort");
        final String username = config.getUsername();
        final String password = config.getPassword();
        final InetSocketAddress proxyAddress = InetSocketAddress.createUnresolved(host, port);
        SocksAuthenticationHelper.validateCredentials(username, password);
        return (raw, probe) -> new SocksSocket(raw, proxyAddress, new ProxyCredentials(username, password), probe);
    }

    SocksSocket(final Socket physical, final InetSocketAddress proxyAddress, final ProxyCredentials credentials,
            @Nullable final ProbeControl probe)
            throws SocketException {
        this.physical = requireNonNull(physical, "unconnectedSocket");
        this.probe = probe;
        if (observe(physical::isConnected)) { throw new SocketException("Authenticated SOCKS requires an unconnected physical socket"); }
        if (physical instanceof SSLSocket) { throw new SocketException("Authenticated SOCKS requires a plain physical socket before TLS layering"); }
        this.proxyAddress = requireNonNull(proxyAddress, "proxyAddress");
        this.credentials = credentials;
    }

    @Override public void connect(final SocketAddress endpoint) throws IOException { connect(endpoint, 0); }

    @Override public void connect(final SocketAddress endpoint, final int timeout) throws IOException {
        if (endpoint == null) { throw new IllegalArgumentException("connect: The address cannot be null"); }
        if (timeout < 0) { throw new IllegalArgumentException("connect: timeout cannot be negative"); }
        requireOpen();
        synchronized (state) {
            if (connected || connecting) { throw new SocketException("Socket is already connected or connecting"); }
        }
        if (!(endpoint instanceof InetSocketAddress)) { throw new IllegalArgumentException("Unsupported address type"); }
        final InetSocketAddress target = (InetSocketAddress) endpoint;
        requireActiveSetup();
        checkDestinationPermission(target);
        synchronized (state) {
            if (closed) { throw new SocketException("Socket is closed"); }
            if (connected || connecting) { throw new SocketException("Socket is already connected or connecting"); }
            connecting = true;
        }
        try {
            establishTunnel(target, new ConnectBudget(timeout));
            publishDestination(target);
        } catch (IOException | RuntimeException | Error failure) {
            observeInterruption();
            closeAfterFailure(this, failure);
            throw failure;
        } finally {
            connecting = false;
        }
    }

    private void establishTunnel(final InetSocketAddress target, final ConnectBudget budget) throws IOException {
        requireActiveSetup();
        final int ordinaryReadTimeout = observe(physical::getSoTimeout);
        connectToProxy(budget);
        negotiateTunnel(target, new NegotiationSocket(budget));
        requireActiveSetup();
        budget.remainingMillis();
        physical.setSoTimeout(ordinaryReadTimeout);
    }

    private void connectToProxy(final ConnectBudget budget) throws IOException {
        requireActiveSetup();
        final InetSocketAddress proxy = proxyAddress.isUnresolved()
                ? new InetSocketAddress(proxyAddress.getHostString(), proxyAddress.getPort()) : proxyAddress;
        requireActiveSetup();
        physical.connect(proxy, budget.remainingMillis());
    }

    private void negotiateTunnel(final InetSocketAddress target, final Socket negotiation) throws IOException {
        requireActiveSetup();
        if (SocksAuthenticationHelper.shouldAuthenticate(negotiation)) {
            requireActiveSetup();
            SocksAuthenticationHelper.performUserPasswordAuthentication(negotiation, credentials);
        }
        requireActiveSetup();
        SocksCommandSender.send(negotiation, target);
    }

    private void publishDestination(final InetSocketAddress target) throws SocketException {
        requireOpen();
        requireActiveSetup();
        synchronized (state) {
            if (closed) { throw new SocketException("Socket was closed during SOCKS setup"); }
            destination = target;
            connected = true;
        }
    }

    private void requireActiveSetup() {
        if (probe != null) {
            probe.requireActiveSetup();
        }
    }

    private void observeInterruption() {
        if (probe != null) {
            probe.observe();
        }
    }

    @FunctionalInterface
    private interface SocketCall<T, E extends Exception> {
        T invoke() throws E;
    }

    /** Calls on the physical socket can consume a signal, including when a read or a close throws. */
    private <T, E extends Exception> T observe(final SocketCall<T, E> call) throws E {
        observeInterruption();
        try {
            return call.invoke();
        } finally {
            observeInterruption();
        }
    }

    @SuppressWarnings("removal")
    private static void checkDestinationPermission(final InetSocketAddress target) {
        final SecurityManager security = System.getSecurityManager();
        if (security != null) {
            security.checkConnect(target.isUnresolved() ? target.getHostString() : target.getAddress().getHostAddress(), target.getPort());
        }
    }

    private void requireOpen() throws SocketException {
        if (isClosed()) { throw new SocketException("Socket is closed"); }
    }

    private void requireConnected() throws SocketException {
        requireOpen();
        if (!connected) { throw new SocketException("Socket is not connected"); }
    }

    private static void closeAfterFailure(final Closeable owner, final Throwable failure) {
        try {
            owner.close();
        } catch (IOException | RuntimeException | Error cleanup) {
            if (cleanup != failure) { failure.addSuppressed(cleanup); }
        }
    }

    @Override public void close() throws IOException {
        observeInterruption();
        synchronized (state) {
            if (closed) { return; }
            closed = true;
        }
        // No state monitor is held across physical disposal or blocking protocol work.
        try {
            final boolean alreadyClosed;
            try {
                alreadyClosed = observe(physical::isClosed);
            } catch (RuntimeException | Error statusFailure) {
                // Only a confirmed earlier close can discharge this owner's disposal obligation.
                if (probe != null) { probe.reportSocketStatusFailure(); }
                closeAfterFailure(this::closePhysical, statusFailure);
                throw statusFailure;
            }
            if (!alreadyClosed) { closePhysical(); }
        } finally {
            observeInterruption();
        }
    }

    private void closePhysical() throws IOException {
        try {
            physical.close();
        } catch (IOException | RuntimeException | Error failure) {
            // A setup failure can suppress this exception before the probe sees the facade again.
            if (probe != null) { probe.reportSocketCloseFailure(); }
            throw failure;
        }
    }

    @Override public InputStream getInputStream() throws IOException { requireConnected(); return observe(physical::getInputStream); }
    @Override public OutputStream getOutputStream() throws IOException { requireConnected(); return observe(physical::getOutputStream); }
    @Override public void bind(final SocketAddress point) throws IOException {
        requireOpen();
        requireActiveSetup();
        try {
            physical.bind(point);
        } finally {
            observeInterruption();
        }
    }
    @Override public InetAddress getInetAddress() { return connected ? destination.getAddress() : null; }
    @Override public int getPort() { return connected ? destination.getPort() : 0; }
    @Override public SocketAddress getRemoteSocketAddress() { return connected ? destination : null; }
    @Override public InetAddress getLocalAddress() { return physical.getLocalAddress(); }
    @Override public int getLocalPort() { return physical.getLocalPort(); }
    @Override public SocketAddress getLocalSocketAddress() { return physical.getLocalSocketAddress(); }
    @Override public SocketChannel getChannel() { return physical.getChannel(); }
    @Override public boolean isConnected() { return connected; }
    @Override public boolean isBound() { return physical.isBound(); }
    @Override public boolean isClosed() { return closed || observe(physical::isClosed); }
    @Override public boolean isInputShutdown() { return physical.isInputShutdown(); }
    @Override public boolean isOutputShutdown() { return physical.isOutputShutdown(); }
    @Override public void shutdownInput() throws IOException { requireConnected(); physical.shutdownInput(); }
    @Override public void shutdownOutput() throws IOException { requireConnected(); physical.shutdownOutput(); }
    @Override public void setTcpNoDelay(final boolean value) throws SocketException { requireOpen(); physical.setTcpNoDelay(value); }
    @Override public boolean getTcpNoDelay() throws SocketException { requireOpen(); return physical.getTcpNoDelay(); }
    @Override public void setSoLinger(final boolean enabled, final int value) throws SocketException { requireOpen(); physical.setSoLinger(enabled, value); }
    @Override public int getSoLinger() throws SocketException { requireOpen(); return physical.getSoLinger(); }
    @Override public void sendUrgentData(final int value) throws IOException { requireConnected(); physical.sendUrgentData(value); }
    @Override public void setOOBInline(final boolean value) throws SocketException { requireOpen(); physical.setOOBInline(value); }
    @Override public boolean getOOBInline() throws SocketException { requireOpen(); return physical.getOOBInline(); }
    @Override public void setSoTimeout(final int value) throws SocketException {
        requireOpen();
        try {
            physical.setSoTimeout(value);
        } finally {
            observeInterruption();
        }
    }
    @Override public int getSoTimeout() throws SocketException { requireOpen(); return observe(physical::getSoTimeout); }
    @Override public void setSendBufferSize(final int value) throws SocketException { requireOpen(); physical.setSendBufferSize(value); }
    @Override public int getSendBufferSize() throws SocketException { requireOpen(); return physical.getSendBufferSize(); }
    @Override public void setReceiveBufferSize(final int value) throws SocketException { requireOpen(); physical.setReceiveBufferSize(value); }
    @Override public int getReceiveBufferSize() throws SocketException { requireOpen(); return physical.getReceiveBufferSize(); }
    @Override public void setKeepAlive(final boolean value) throws SocketException { requireOpen(); physical.setKeepAlive(value); }
    @Override public boolean getKeepAlive() throws SocketException { requireOpen(); return physical.getKeepAlive(); }
    @Override public void setTrafficClass(final int value) throws SocketException { requireOpen(); physical.setTrafficClass(value); }
    @Override public int getTrafficClass() throws SocketException { requireOpen(); return physical.getTrafficClass(); }
    @Override public void setReuseAddress(final boolean value) throws SocketException { requireOpen(); physical.setReuseAddress(value); }
    @Override public boolean getReuseAddress() throws SocketException { requireOpen(); return physical.getReuseAddress(); }
    @Override public void setPerformancePreferences(final int connection, final int latency, final int bandwidth) {
        physical.setPerformancePreferences(connection, latency, bandwidth);
    }
    @Override public <T> Socket setOption(final SocketOption<T> option, final T value) throws IOException {
        requireOpen(); physical.setOption(option, value); return this;
    }
    @Override public <T> T getOption(final SocketOption<T> option) throws IOException { requireOpen(); return physical.getOption(option); }
    @Override public Set<SocketOption<?>> supportedOptions() { return physical.supportedOptions(); }
    @Override public String toString() { return connected ? "SocksSocket[remote=" + destination + "]" : "SocksSocket[unconnected]"; }

    private final class NegotiationSocket extends Socket {
        private final ConnectBudget budget;
        private NegotiationSocket(final ConnectBudget budget) { this.budget = budget; }
        @Override public InputStream getInputStream() throws IOException {
            return new FilterInputStream(observe(physical::getInputStream)) {
                @Override public int read() throws IOException {
                    prepareReplyRead();
                    return observe(in::read);
                }
                @Override public int read(final byte[] bytes, final int offset, final int length) throws IOException {
                    if (length == 0) { return 0; }
                    prepareReplyRead();
                    return observe(() -> in.read(bytes, offset, length));
                }
            };
        }

        /** Finish the outstanding reply, even if its first byte or a timeout callback interrupted the caller. */
        private void prepareReplyRead() throws IOException {
            observeInterruption();
            try {
                physical.setSoTimeout(budget.remainingMillis());
            } finally {
                observeInterruption();
            }
        }

        @Override public OutputStream getOutputStream() throws IOException {
            requireActiveSetup();
            return new FilterOutputStream(observe(physical::getOutputStream)) {
                @Override public void write(final int value) throws IOException {
                    writeRequest(() -> out.write(value));
                }
                @Override public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                    writeRequest(() -> out.write(bytes, offset, length));
                }
                @Override public void flush() throws IOException {
                    // Finish sending a request already written, without granting permission for a new one.
                    withinBudget(out::flush);
                }
            };
        }

        private void writeRequest(final Write request) throws IOException {
            requireActiveSetup();
            withinBudget(request);
        }

        private void withinBudget(final Write operation) throws IOException {
            observeInterruption();
            budget.remainingMillis();
            try {
                operation.run();
            } finally {
                observeInterruption();
            }
            budget.remainingMillis();
        }

        @Override public void close() throws IOException { SocksSocket.this.close(); }
    }

    @FunctionalInterface
    private interface Write {
        void run() throws IOException;
    }

    private static final class ConnectBudget {
        private final int timeout;
        private final long started = System.nanoTime();
        private ConnectBudget(final int timeout) { this.timeout = timeout; }
        private int remainingMillis() throws SocketTimeoutException {
            if (timeout == 0) { return 0; }
            final long remaining = TimeUnit.MILLISECONDS.toNanos(timeout) - (System.nanoTime() - started);
            if (remaining <= 0) { throw new SocketTimeoutException("SOCKS connection setup timed out"); }
            return (int) Math.min(Integer.MAX_VALUE, (remaining + 999999L) / 1000000L);
        }
    }
}
