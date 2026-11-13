package org.simplejavamail.internal.mailprovider.angus;

import org.eclipse.angus.mail.util.PropUtil;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.Properties;
import java.util.Objects;
import javax.net.SocketFactory;

/**
 * Gives Angus an unconnected socket while retaining its timeout, bind, HTTP CONNECT, TLS and authentication implementation.
 * The per-factory binding supplies the transport identity missing from SocketFactory's no-argument API.
 */
final class AngusSocketFactory extends SocketFactory {

    private final Properties properties;
    private final String prefix;
    @Nullable private final InetSocketAddress socksEndpoint;
    @Nullable private final String configuredSocksHost;
    private final int configuredSocksPort;
    private final ThreadLocal<SocketTracker> connectingTransport = new ThreadLocal<>();

    AngusSocketFactory(final Properties properties, final String prefix) {
        this(properties, prefix, null);
    }

    AngusSocketFactory(final Properties properties, final String prefix, @Nullable final InetSocketAddress socksEndpoint) {
        this.properties = properties;
        this.prefix = prefix;
        this.socksEndpoint = socksEndpoint;
        this.configuredSocksHost = properties.getProperty(prefix + ".socks.host");
        this.configuredSocksPort = configuredSocksHost == null ? 1080
                : resolveSocksPort(properties, configuredSocksHost, configuredSocksHost.indexOf(':'));
    }

    /** A probe owns its property copy; a changed route resumes ordinary provider property interpretation. */
    AngusSocketFactory rebind(final Properties probeProperties) {
        return new AngusSocketFactory(probeProperties, prefix, matchesConfiguredProxy(probeProperties) ? socksEndpoint : null);
    }

    @Nullable
    SocketTracker bind(final SocketTracker transport) {
        final SocketTracker previous = connectingTransport.get();
        connectingTransport.set(transport);
        return previous;
    }

    void restore(@Nullable final SocketTracker previous) {
        if (previous == null) {
            connectingTransport.remove();
        } else {
            connectingTransport.set(previous);
        }
    }

    @Override
    public Socket createSocket() throws IOException {
        final Socket socket = createUnconnectedSocket();
        final SocketTracker transport = connectingTransport.get();
        if (transport != null) {
            transport.track(socket);
        }
        return socket;
    }

    private Socket createUnconnectedSocket() throws IOException {
        // A supplied SocketFactory bypasses Angus's SOCKS construction, so preserve its proxy choice here.
        final String socksHost = properties.getProperty(prefix + ".socks.host");
        if (socksHost != null && properties.getProperty(prefix + ".proxy.host") == null) {
            if (socksEndpoint != null && matchesConfiguredProxy(properties)) {
                return new Socket(new Proxy(Proxy.Type.SOCKS,
                        new InetSocketAddress(socksEndpoint.getHostString(), socksEndpoint.getPort())));
            }
            final int separator = socksHost.indexOf(':');
            final String host = separator < 0 ? socksHost : socksHost.substring(0, separator);
            final int port = resolveSocksPort(properties, socksHost, separator);
            return new Socket(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(host, port)));
        }
        final boolean pipelining = PropUtil.getBooleanProperty(properties, prefix + ".pipelining", false);
        return PropUtil.getBooleanProperty(properties, prefix + ".usesocketchannels", pipelining)
                ? SocketChannel.open().socket() : new Socket();
    }

    private boolean matchesConfiguredProxy(final Properties selected) {
        final String host = selected.getProperty(prefix + ".socks.host");
        return Objects.equals(configuredSocksHost, host) && host != null
                && configuredSocksPort == resolveSocksPort(selected, host, host.indexOf(':'));
    }

    private int resolveSocksPort(final Properties selected, final String socksHost, final int separator) {
        int defaultPort = 1080;
        if (separator >= 0) {
            try {
                defaultPort = Integer.parseInt(socksHost.substring(separator + 1));
            } catch (NumberFormatException ignored) {
                // Keep Angus's existing default for a malformed inline port.
            }
        }
        return PropUtil.getIntProperty(selected, prefix + ".socks.port", defaultPort);
    }

    @Override
    public Socket createSocket(final String host, final int port) throws IOException {
        return connectSocket(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port) throws IOException {
        return connectSocket(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(final String host, final int port, final InetAddress localHost, final int localPort) throws IOException {
        return connectSocket(new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port, final InetAddress localHost, final int localPort) throws IOException {
        return connectSocket(new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
    }

    private Socket connectSocket(final InetSocketAddress remoteAddress, @Nullable final InetSocketAddress localAddress) throws IOException {
        final Socket socket = createSocket();
        try {
            if (localAddress != null) {
                socket.bind(localAddress);
            }
            socket.connect(remoteAddress);
            return socket;
        } catch (IOException | RuntimeException failure) {
            try {
                socket.close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /** Both managed sends and dedicated probes must retain a socket before Angus finishes connection setup. */
    @FunctionalInterface
    interface SocketTracker {
        void track(Socket socket) throws IOException;
    }
}
