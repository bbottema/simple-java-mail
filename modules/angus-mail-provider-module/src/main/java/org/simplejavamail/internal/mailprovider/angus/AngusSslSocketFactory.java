package org.simplejavamail.internal.mailprovider.angus;

import org.eclipse.angus.mail.util.MailSSLSocketFactory;
import org.jetbrains.annotations.Nullable;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Closes the connected socket if an application TLS factory fails before returning its wrapper to Angus.
 * Angus still performs the handshake, trust checks and protocol configuration. Class-based factories initialize only when used.
 * The MailSSLSocketFactory subtype keeps Angus's post-handshake trust hook active; all TLS work uses the original factory.
 */
final class AngusSslSocketFactory extends MailSSLSocketFactory {
    @Nullable private final SSLSocketFactory instance;
    @Nullable private final String factoryClassName;
    private final String propertyName;
    @Nullable private final ProbeInterruption probe;
    private final boolean requireTlsSocket;
    // A class can return a different factory per connection. Weak keys also cover sockets rejected before the trust hook runs.
    private final Map<SSLSocket, SSLSocketFactory> socketFactories = Collections.synchronizedMap(new WeakHashMap<>());

    AngusSslSocketFactory(final SSLSocketFactory instance, final String propertyName) throws GeneralSecurityException {
        this(instance, null, propertyName, null, false);
    }

    AngusSslSocketFactory(final Class<?> factoryClass, final String propertyName) throws GeneralSecurityException {
        this(null, factoryClass.getName(), propertyName, null, false);
    }

    private AngusSslSocketFactory(@Nullable final SSLSocketFactory instance, @Nullable final String factoryClassName,
            final String propertyName, @Nullable final ProbeInterruption probe, final boolean requireTlsSocket) throws GeneralSecurityException {
        this.requireTlsSocket = requireTlsSocket;
        this.instance = instance;
        this.factoryClassName = factoryClassName;
        this.propertyName = propertyName;
        this.probe = probe;
    }

    AngusSslSocketFactory requiringTlsSocket() throws GeneralSecurityException {
        return new AngusSslSocketFactory(instance, factoryClassName, propertyName, probe, true);
    }

    /** The source decorator can still be serving other connections. Keep its trust associations private. */
    AngusSslSocketFactory forProbe(final ProbeInterruption interruption) {
        try {
            return new AngusSslSocketFactory(instance, factoryClassName, propertyName, interruption, requireTlsSocket);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Could not prepare the TLS factory for this connection check.", failure);
        }
    }

    @Override
    public Socket createSocket(final Socket socket, final String host, final int port, final boolean autoClose) throws IOException {
        return create(socket, autoClose, factory -> factory.createSocket(socket, host, port, autoClose));
    }

    @Override
    public Socket createSocket(final Socket socket, final InputStream consumed, final boolean autoClose) throws IOException {
        return create(socket, autoClose, factory -> factory.createSocket(socket, consumed, autoClose));
    }

    @FunctionalInterface
    private interface Creation {
        Socket open(SSLSocketFactory factory) throws IOException;
    }

    /** Before wrapping, autoClose determines ownership. Once a wrapper exists, dispose through it. */
    private Socket create(@Nullable final Socket raw, final boolean autoClose, final Creation creation) throws IOException {
        Socket owned = autoClose ? raw : null;
        try {
            final SSLSocketFactory factory = activeDelegate();
            final Socket created = creation.open(factory);
            if (created != null) {
                owned = created;
            }
            if (probe != null) {
                probe.requireActiveSetup();
            }
            // Angus only runs the verifier on an SSLSocket. Never hand a plain result back to a pinned connection.
            if (requireTlsSocket && !(created instanceof SSLSocket)) {
                throw new IOException("The factory for " + propertyName + " must return a TLS socket to check the relay's public key pins.");
            }
            retainTrustFactory(factory, created);
            if (probe != null) {
                probe.requireActiveSetup();
            }
            return created;
        } catch (IOException | RuntimeException | Error failure) {
            if (probe != null) {
                probe.observe();
            }
            if (owned != null) {
                closeFailedSocket(owned, failure);
            }
            throw failure;
        } finally {
            if (probe != null) {
                probe.observe();
            }
        }
    }

    private SSLSocketFactory activeDelegate() {
        if (probe == null) {
            return delegate();
        }
        probe.requireActiveSetup();
        final SSLSocketFactory selected = probe.read(this::delegate);
        probe.requireActiveSetup();
        return selected;
    }

    private void retainTrustFactory(final SSLSocketFactory factory, final Socket socket) {
        if (socket instanceof SSLSocket) {
            socketFactories.put((SSLSocket) socket, factory);
        }
    }

    @Override
    public boolean isServerTrusted(final String host, final SSLSocket socket) {
        try {
            return checkSelectedFactory(host, socket);
        } catch (RuntimeException | Error failure) {
            // Angus closes a rejected socket itself. A throwing trust callback escapes before that handoff.
            if (probe != null) {
                probe.observe();
            }
            closeFailedSocket(socket, failure);
            throw failure;
        } finally {
            if (probe != null) {
                probe.observe();
            }
        }
    }

    private boolean checkSelectedFactory(final String host, final SSLSocket socket) {
        final SSLSocketFactory factory = probe == null ? socketFactories.remove(socket) : probe.read(() -> socketFactories.remove(socket));
        if (factory == null) {
            return false;
        }
        if (factory instanceof MailSSLSocketFactory) {
            final MailSSLSocketFactory original = (MailSSLSocketFactory) factory;
            return probe == null ? original.isServerTrusted(host, socket) : probe.read(() -> original.isServerTrusted(host, socket));
        }
        // Ordinary factories already apply their trust manager during Angus's handshake.
        return true;
    }

    private void closeFailedSocket(final Socket socket, final Throwable failure) {
        try {
            if (probe == null) { socket.close(); }
            else { probe.closeSocket(socket); }
        } catch (IOException | RuntimeException | Error cleanupFailure) {
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    private SSLSocketFactory delegate() {
        if (instance != null) {
            return instance;
        }
        try {
            final Method factoryMethod = AngusSocketFactories.loadFactoryClass(factoryClassName, probe).getMethod("getDefault");
            if (!Modifier.isStatic(factoryMethod.getModifiers())) {
                throw new NoSuchMethodException("getDefault() must be public and static");
            }
            if (probe != null) {
                probe.requireActiveSetup();
            }
            final Object resolved = factoryMethod.invoke(null);
            if (resolved instanceof SSLSocketFactory) {
                return (SSLSocketFactory) resolved;
            }
            throw new IllegalStateException("The class configured by '" + propertyName + ".class' did not return an SSLSocketFactory. "
                    + "Check its public static getDefault() method, or supply an instance with withCustomSSLFactoryInstance().");
        } catch (InvocationTargetException failure) {
            return rethrowFactoryFailure(failure.getCause());
        } catch (ReflectiveOperationException | SecurityException failure) {
            throw new IllegalStateException("Couldn't use the SSL factory configured by '" + propertyName + ".class'. "
                    + "Check its public static getDefault() method. For a modular application, export its package to "
                    + "org.simplejavamail.mailprovider.angus, or supply an instance with withCustomSSLFactoryInstance().", failure);
        }
    }

    private static SSLSocketFactory rethrowFactoryFailure(final Throwable failure) {
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        if (failure instanceof Error) {
            throw (Error) failure;
        }
        throw new IllegalStateException("The configured SSL factory's getDefault() method failed. "
                + "Check the cause in your factory, or supply a working instance with withCustomSSLFactoryInstance().", failure);
    }

    @Override
    public String[] getDefaultCipherSuites() {
        final var factory = activeDelegate();
        return probe == null ? factory.getDefaultCipherSuites() : probe.read(factory::getDefaultCipherSuites);
    }

    @Override
    public String[] getSupportedCipherSuites() {
        final var factory = activeDelegate();
        return probe == null ? factory.getSupportedCipherSuites() : probe.read(factory::getSupportedCipherSuites);
    }

    @Override
    public Socket createSocket() throws IOException {
        return create(null, false, SSLSocketFactory::createSocket);
    }

    @Override
    public Socket createSocket(final String host, final int port) throws IOException {
        return create(null, false, factory -> factory.createSocket(host, port));
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port) throws IOException {
        return create(null, false, factory -> factory.createSocket(host, port));
    }

    @Override
    public Socket createSocket(final String host, final int port, final InetAddress localHost, final int localPort) throws IOException {
        return create(null, false, factory -> factory.createSocket(host, port, localHost, localPort));
    }

    @Override
    public Socket createSocket(final InetAddress host, final int port, final InetAddress localHost, final int localPort) throws IOException {
        return create(null, false, factory -> factory.createSocket(host, port, localHost, localPort));
    }
}
