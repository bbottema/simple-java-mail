package org.simplejavamail.internal.mailprovider.angus;

import org.eclipse.angus.mail.util.PropUtil;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider;
import org.simplejavamail.internal.util.SocketFactoryConfiguration;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.channels.SocketChannel;
import java.util.Properties;
import java.util.Objects;
import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLSocket;

/**
 * Gives Angus an unconnected socket while retaining its timeout, bind, HTTP CONNECT, TLS and authentication implementation.
 * The per-factory binding supplies the transport identity missing from SocketFactory's no-argument API.
 */
final class AngusSocketFactory extends SocketFactory implements SocketFactoryConfiguration {

    private final Properties properties;
    private final String prefix;
    @Nullable private final ProbeInterruption probe;
    @Nullable private final InetSocketAddress socksEndpoint;
    @Nullable private final String configuredSocksHost;
    private final int configuredSocksPort;
    private final ThreadLocal<SocketTracker> connectingTransport = new ThreadLocal<>();
    @Nullable private final AuthenticatedSocksSocketProvider socksProvider;
    @Nullable private final Object transportDelegate;
    @Nullable private final Object transportDelegateClass;

    AngusSocketFactory(final Properties properties, final String prefix) {
        this(properties, prefix, null, null, null);
    }

    AngusSocketFactory(final Properties properties, final String prefix, @Nullable final InetSocketAddress socksEndpoint) {
        this(properties, prefix, socksEndpoint, null, null);
    }

    AngusSocketFactory(final Properties properties, final String prefix, @Nullable final AuthenticatedSocksSocketProvider socksProvider) {
        this(properties, prefix, null, socksProvider, null);
    }

    private AngusSocketFactory(final Properties properties, final String prefix, @Nullable final InetSocketAddress socksEndpoint,
            @Nullable final AuthenticatedSocksSocketProvider socksProvider, @Nullable final ProbeInterruption probe) {
        this.properties = properties;
        this.prefix = prefix;
        this.probe = probe;
        this.socksEndpoint = socksEndpoint;
        this.configuredSocksHost = setting(prefix + ".socks.host");
        this.configuredSocksPort = configuredSocksHost == null ? 1080
                : resolveSocksPort(properties, configuredSocksHost, configuredSocksHost.indexOf(':'), probe);
        this.socksProvider = socksProvider;
        final Object declared = socksProvider == null ? null : instance(prefix + ".socketFactory.transport");
        if (declared instanceof AngusSocketFactory) {
            final AngusSocketFactory original = (AngusSocketFactory) declared;
            this.transportDelegate = original.transportDelegate;
            this.transportDelegateClass = original.transportDelegateClass;
        } else {
            this.transportDelegate = declared;
            this.transportDelegateClass = socksProvider == null ? null : transportClass();
        }
    }

    /** A probe owns its property copy. A changed anonymous route resumes ordinary provider property interpretation. */
    AngusSocketFactory rebind(final Properties probeProperties, final ProbeInterruption interruption) {
        final boolean unchanged = matchesConfiguredProxy(probeProperties, interruption);
        return new AngusSocketFactory(probeProperties, prefix, unchanged ? socksEndpoint : null, socksProvider, interruption);
    }

    @Nullable
    private Object transportClass() {
        final String key = prefix + ".socketFactory.transport.class";
        final String inherited = setting(key);
        return probe == null ? properties.getOrDefault(key, inherited) : probe.read(() -> properties.getOrDefault(key, inherited));
    }

    @Nullable
    private String setting(final String key) {
        return probe == null ? properties.getProperty(key) : probe.read(() -> properties.getProperty(key));
    }

    @Nullable
    private Object instance(final String key) {
        return probe == null ? properties.get(key) : probe.read(() -> properties.get(key));
    }

    private boolean enabled(final String name, final boolean fallback) {
        return probe == null ? PropUtil.getBooleanProperty(properties, prefix + name, fallback)
                : probe.read(() -> PropUtil.getBooleanProperty(properties, prefix + name, fallback));
    }

    @Override
    public Object configuredInstance() {
        return transportDelegate == null ? this : transportDelegate;
    }

    boolean isDirectSocksFactory() {
        return socksProvider != null;
    }

    boolean ownsPhysicalSocket() {
        final Object regular = instance(prefix + ".socketFactory");
        final boolean internalDefault = regular instanceof AngusSocketFactory && !((AngusSocketFactory) regular).isDirectSocksFactory();
        return transportDelegate == null && transportDelegateClass == null
                && (regular == null || internalDefault) && setting(prefix + ".socketFactory.class") == null
                && instance(prefix + ".ssl.socketFactory") == null && setting(prefix + ".ssl.socketFactory.class") == null;
    }

    AngusSocketFactory forProbe(final Properties probeProperties, final ProbeInterruption interruption) {
        // Avoid capturing this decorator as its own delegate when a private probe copies the source properties.
        return new AngusSocketFactory(probeProperties, prefix, null, socksProvider, interruption);
    }

    @Nullable
    static AngusSocketFactory find(final Properties properties, final String prefix) {
        return find(properties, prefix, () -> { });
    }

    @Nullable
    static AngusSocketFactory find(final Properties properties, final String prefix, final Runnable afterLookup) {
        final Object transport = properties.get(prefix + ".socketFactory.transport");
        afterLookup.run();
        final Object regular = properties.get(prefix + ".socketFactory");
        afterLookup.run();
        return transport instanceof AngusSocketFactory ? (AngusSocketFactory) transport
                : transport == null && properties.getProperty(prefix + ".socketFactory.transport.class") == null
                && regular instanceof AngusSocketFactory ? (AngusSocketFactory) regular : null;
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
        requireActiveProbe();
        Socket owned = null;
        try {
            owned = socksProvider == null ? createUnconnectedSocket() : createDirectPhysicalSocket();
            if (owned == null) {
                throw new IOException("The configured physical socket factory returned no socket");
            }
            requireActiveProbe();
            if (socksProvider != null) {
                verifyPhysicalSocket(owned);
            }
            requireActiveProbe();
            final SocketTracker transport = connectingTransport.get();
            // An ordinary send needs the physical socket immediately for cancellation.
            // A probe transfers cleanup only after its factory is ready to return.
            if (transport != null && probe == null) {
                transport.track(owned);
            }
            // HTTP CONNECT has the same precedence over SOCKS as the native Angus path.
            final boolean wrap = socksProvider != null && setting(prefix + ".proxy.host") == null;
            requireActiveProbe();
            if (wrap) {
                // The facade owns disposal as soon as wrapping succeeds, even if the caller just stopped.
                final Socket facade = probe == null ? socksProvider.wrap(owned) : socksProvider.wrap(owned, probe);
                if (facade == null) {
                    throw new IOException("The SOCKS provider returned no socket");
                }
                owned = facade;
                requireActiveProbe();
            }
            if (transport != null && probe != null) {
                transport.track(owned);
            }
            return owned;
        } catch (IOException | RuntimeException | Error failure) {
            if (owned != null) {
                disposeFailedSocket(owned, failure);
            } else if (probe != null) {
                probe.observe();
            }
            throw failure;
        }
    }

    private void requireActiveProbe() {
        if (probe != null) {
            probe.requireActiveSetup();
        }
    }

    private void verifyPhysicalSocket(final Socket socket) throws IOException {
        final boolean closed = socket.isClosed();
        requireActiveProbe();
        if (closed || socket.isConnected() || socket instanceof SSLSocket) {
            throw new IOException("An authenticated SOCKS transport factory must return an open, unconnected, non-SSL socket");
        }
    }

    private void disposeFailedSocket(final Socket socket, final Throwable failure) {
        if (probe != null) {
            probe.observe();
        }
        try {
            if (probe == null) { socket.close(); }
            else { probe.closeSocket(socket); }
        } catch (IOException | RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
        } finally {
            if (probe != null) {
                probe.observe();
            }
        }
    }

    private Socket createDirectPhysicalSocket() throws IOException {
        if (transportDelegate != null) {
            if (!(transportDelegate instanceof SocketFactory)) {
                throw new IOException(prefix + ".socketFactory.transport must be a SocketFactory instance");
            }
            return ((SocketFactory) transportDelegate).createSocket();
        }
        if (transportDelegateClass != null) {
            if (!(transportDelegateClass instanceof String) || ((String) transportDelegateClass).isEmpty()) {
                throw new IOException(prefix + ".socketFactory.transport.class must be a non-empty class name");
            }
            final SocketFactory factory = AngusSocketFactories.resolveFactory((String) transportDelegateClass,
                    prefix + ".socketFactory.transport.class", probe);
            requireActiveProbe();
            return factory.createSocket();
        }
        final SocketFactory regular = selectedLegacyFactory();
        requireActiveProbe();
        if (regular != null && !(regular instanceof SSLSocketFactory)) {
            // A former owned Session can retain our ordinary factory after shutdown. Its SOCKS properties now describe the remote
            // authenticated endpoint; invoking its legacy creator would introduce a second, anonymous SOCKS layer.
            if (regular instanceof AngusSocketFactory && !((AngusSocketFactory) regular).isDirectSocksFactory()) {
                return createDefaultPhysicalSocket();
            }
            final Socket selected = regular.createSocket();
            // Legacy factories may successfully decline physical creation; an explicit independent transport may not.
            if (selected != null) {
                return selected;
            }
            requireActiveProbe();
        }
        return createDefaultPhysicalSocket();
    }

    private Socket createDefaultPhysicalSocket() throws IOException {
        final boolean channel = enabled(".usesocketchannels", false);
        requireActiveProbe();
        return channel ? SocketChannel.open().socket() : new Socket(Proxy.NO_PROXY);
    }

    @Nullable
    private SocketFactory selectedLegacyFactory() throws IOException {
        try {
            // Pinned SMTPSSLTransport keeps implicit TLS even when smtps.ssl.enable=false.
            if (prefix.equals("mail.smtps") || enabled(".ssl.enable", false)) {
                final SocketFactory ssl = legacyFactory(prefix + ".ssl.socketFactory");
                if (ssl != null) {
                    return ssl;
                }
            }
            return legacyFactory(prefix + ".socketFactory");
        } catch (IOException | RuntimeException failure) {
            // This is only factory resolution. Never retry after invoking createSocket, proxy setup, TLS or SMTP.
            if ((probe == null || !probe.observe()) && enabled(".socketFactory.fallback", true)) {
                return null;
            }
            throw failure;
        }
    }

    @Nullable
    private SocketFactory legacyFactory(final String key) throws IOException {
        final Object configured = instance(key);
        if (configured instanceof SocketFactory) {
            return (SocketFactory) configured;
        }
        final String className = setting(key + ".class");
        return className == null || className.isEmpty() ? null : AngusSocketFactories.resolveLegacyFactory(className, key + ".class", probe);
    }

    private Socket createUnconnectedSocket() throws IOException {
        // A supplied SocketFactory bypasses Angus's SOCKS construction, so preserve its proxy choice here.
        final String socksHost = setting(prefix + ".socks.host");
        if (socksHost != null && setting(prefix + ".proxy.host") == null) {
            if (socksEndpoint != null && matchesConfiguredProxy(properties, probe)) {
                return socksSocket(socksEndpoint.getHostString(), socksEndpoint.getPort());
            }
            final int separator = socksHost.indexOf(':');
            final String host = separator < 0 ? socksHost : socksHost.substring(0, separator);
            final int port = resolveSocksPort(properties, socksHost, separator, probe);
            return socksSocket(host, port);
        }
        final boolean channel = enabled(".usesocketchannels", false);
        requireActiveProbe();
        return channel ? SocketChannel.open().socket() : new Socket();
    }

    private Socket socksSocket(final String host, final int port) {
        requireActiveProbe();
        final var address = new InetSocketAddress(host, port);
        requireActiveProbe();
        return new Socket(new Proxy(Proxy.Type.SOCKS, address));
    }

    private boolean matchesConfiguredProxy(final Properties selected, @Nullable final ProbeInterruption interruption) {
        final String key = prefix + ".socks.host";
        final String host = interruption == null ? selected.getProperty(key) : interruption.read(() -> selected.getProperty(key));
        return Objects.equals(configuredSocksHost, host) && host != null
                && configuredSocksPort == resolveSocksPort(selected, host, host.indexOf(':'), interruption);
    }

    private int resolveSocksPort(final Properties selected, final String socksHost, final int separator,
            @Nullable final ProbeInterruption interruption) {
        int defaultPort = 1080;
        if (separator >= 0) {
            try {
                defaultPort = Integer.parseInt(socksHost.substring(separator + 1));
            } catch (NumberFormatException ignored) {
                // Keep Angus's existing default for a malformed inline port.
            }
        }
        final int fallback = defaultPort;
        return interruption == null ? PropUtil.getIntProperty(selected, prefix + ".socks.port", fallback)
                : interruption.read(() -> PropUtil.getIntProperty(selected, prefix + ".socks.port", fallback));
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
            requireActiveProbe();
            socket.connect(remoteAddress);
            requireActiveProbe();
            return socket;
        } catch (IOException | RuntimeException | Error failure) {
            disposeFailedSocket(socket, failure);
            throw failure;
        }
    }

    /** Both managed sends and dedicated probes must retain a socket before Angus finishes connection setup. */
    @FunctionalInterface
    interface SocketTracker {
        void track(Socket socket) throws IOException;
    }
}
