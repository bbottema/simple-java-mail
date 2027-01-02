package org.simplejavamail.internal.mailprovider.angus;

import org.eclipse.angus.mail.util.MailSSLSocketFactory;
import org.eclipse.angus.mail.util.PropUtil;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver.IncompatibleSocketFallback;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import java.security.GeneralSecurityException;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Properties;

/** Sets owned-session defaults and adds failure cleanup without changing which application factory Angus selects. */
final class AngusSocketFactories {
    private AngusSocketFactories() {
    }

    static void configureAuthenticatedSocks(final Properties properties, final String prefix, final AuthenticatedSocksSocketProvider provider) {
        properties.put(prefix + ".socketFactory.transport", new AngusSocketFactory(properties, prefix, provider));
    }

    static void configure(final Properties properties, final String prefix) {
        configure(properties, prefix, null);
    }

    static void configure(final Properties properties, final String prefix, @Nullable final InetSocketAddress socksEndpoint) {
        final AngusSocketFactory direct = AngusSocketFactory.find(properties, prefix);
        if (direct != null && direct.isDirectSocksFactory()) {
            defaultFallbackToFalse(properties, prefix);
            // The native transport hook owns setup cleanup and keeps TLS instance/class trust precedence intact.
            return;
        }
        if (hasCustomFactory(properties, prefix)) {
            defaultFallbackToFalse(properties, prefix);
            protectTlsFactory(properties, prefix + ".socketFactory");
            protectTlsFactory(properties, prefix + ".ssl.socketFactory");
        } else {
            properties.put(prefix + ".socketFactory", new AngusSocketFactory(properties, prefix, socksEndpoint));
            // Cancellation must not make SocketFetcher replace our tracked socket with an untracked one.
            properties.setProperty(prefix + ".socketFactory.fallback", "false");
        }
    }

    private static void defaultFallbackToFalse(final Properties properties, final String prefix) {
        if (!properties.containsKey(prefix + ".socketFactory.fallback") && properties.getProperty(prefix + ".socketFactory.fallback") == null) {
            properties.setProperty(prefix + ".socketFactory.fallback", "false");
        }
    }

    private static boolean hasCustomFactory(final Properties properties, final String prefix) {
        return properties.get(prefix + ".socketFactory") != null || properties.getProperty(prefix + ".socketFactory.class") != null
                || properties.get(prefix + ".ssl.socketFactory") != null || properties.getProperty(prefix + ".ssl.socketFactory.class") != null
                || properties.get(prefix + ".socketFactory.transport") != null || properties.getProperty(prefix + ".socketFactory.transport.class") != null;
    }

    static SocketFactory resolveFactory(final String className, final String propertyName, @Nullable final ProbeInterruption probe) throws IOException {
        try {
            final SocketFactory resolved = invokeFactory(className, probe);
            if (resolved != null) {
                return resolved;
            }
            throw new IOException(propertyName + " did not return a SocketFactory");
        } catch (InvocationTargetException failure) {
            final Throwable cause = failure.getCause();
            if (cause instanceof IOException) { throw (IOException) cause; }
            if (cause instanceof RuntimeException) { throw (RuntimeException) cause; }
            if (cause instanceof Error) { throw (Error) cause; }
            throw new IOException("Couldn't resolve the socket factory configured by " + propertyName, cause);
        } catch (ReflectiveOperationException | SecurityException | ClassCastException failure) {
            throw new IOException("Couldn't resolve the socket factory configured by " + propertyName + ". Check its public static getDefault() method "
                    + "and export its package to org.simplejavamail.mailprovider.angus in modular applications.", failure);
        }
    }

    @Nullable
    static SocketFactory resolveLegacyFactory(final String className, final String propertyName, @Nullable final ProbeInterruption probe) throws IOException {
        try {
            return invokeFactory(className, probe);
        } catch (InvocationTargetException failure) {
            final Throwable cause = failure.getCause();
            if (cause instanceof IOException) { throw (IOException) cause; }
            if (cause instanceof RuntimeException) { throw (RuntimeException) cause; }
            // Native legacy resolution catches the reflective wrapper, including when getDefault itself throws an Error.
            throw new IOException("Couldn't resolve the socket factory configured by " + propertyName, failure);
        } catch (ReflectiveOperationException | SecurityException | ClassCastException failure) {
            throw new IOException("Couldn't resolve the socket factory configured by " + propertyName, failure);
        }
    }

    @Nullable
    private static SocketFactory invokeFactory(final String className, @Nullable final ProbeInterruption probe) throws ReflectiveOperationException {
        final Method method = loadFactoryClass(className, probe).getMethod("getDefault");
        if (!Modifier.isStatic(method.getModifiers())) {
            throw new NoSuchMethodException("getDefault() must be public and static");
        }
        if (probe != null) {
            probe.requireActiveSetup();
        }
        return (SocketFactory) method.invoke(null);
    }

    static void requireCompatibleFallback(final Properties settings, final String prefix) {
        final String fallback = prefix + ".socketFactory.fallback";
        final boolean implicitTls = prefix.equals("mail.smtps") || PropUtil.getBooleanProperty(settings, prefix + ".ssl.enable", false);
        if (!implicitTls || !PropUtil.getBooleanProperty(settings, fallback, true)) { return; }

        // STARTTLS upgrades happen after factory selection. A transport factory also owns its whole attempt.
        // Only a legacy factory can send a rejected implicit TLS handshake through another setup attempt.
        if (!hasFactory(settings, prefix + ".socketFactory.transport")
                && (hasFactory(settings, prefix + ".socketFactory") || hasFactory(settings, prefix + ".ssl.socketFactory"))) {
            throw new IncompatibleSocketFallback(fallback, !settings.containsKey(fallback));
        }
    }

    private static boolean hasFactory(final Properties settings, final String key) {
        return settings.get(key) instanceof SocketFactory || !settings.getProperty(key + ".class", "").isEmpty();
    }

    static void requireTlsSockets(final Properties settings, final String prefix) {
        for (String suffix : new String[]{".socketFactory", ".ssl.socketFactory"}) {
            final String key = prefix + suffix;
            protectTlsFactory(settings, key);
            final Object selected = settings.get(key);
            if (selected instanceof AngusSslSocketFactory) {
                try {
                    settings.put(key, ((AngusSslSocketFactory) selected).requiringTlsSocket());
                } catch (GeneralSecurityException unavailable) {
                    throw new IllegalStateException("Cannot check the relay key with " + key + ".", unavailable);
                }
            }
        }
    }

    private static void protectTlsFactory(final Properties properties, final String key) {
        try {
            final Object instance = properties.get(key);
            // Angus recognizes its own exact factory to create an engine with the original trust and client keys.
            if (instance != null && instance.getClass() == MailSSLSocketFactory.class) { return; }
            if (instance instanceof SSLSocketFactory && !(instance instanceof AngusSslSocketFactory)) {
                properties.put(key, new AngusSslSocketFactory((SSLSocketFactory) instance, key));
            } else if (!(instance instanceof SocketFactory)) {
                final Class<?> factoryClass = findFactoryClass(properties.getProperty(key + ".class"));
                if (factoryClass != null && SSLSocketFactory.class.isAssignableFrom(factoryClass)) {
                    properties.put(key, new AngusSslSocketFactory(factoryClass, key));
                }
            }
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Couldn't initialize cleanup for the custom SSL socket factory. "
                    + "Check the TLS provider configuration reported by the cause.", failure);
        }
    }

    @Nullable
    private static Class<?> findFactoryClass(@Nullable final String className) {
        if (className == null || className.isEmpty()) {
            return null;
        }
        try {
            return loadFactoryClass(className, null);
        } catch (ClassNotFoundException | LinkageError | SecurityException unavailable) {
            // Leave a bad class untouched: Angus reports its original failure when connecting, not during offline preparation.
            return null;
        }
    }

    /** Match Angus's context-loader preference without triggering the application's static initializer. */
    static Class<?> loadFactoryClass(final String className, @Nullable final ProbeInterruption probe) throws ClassNotFoundException {
        if (probe != null) {
            probe.requireActiveSetup();
        }
        final ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        if (contextLoader != null) {
            try {
                return probe == null ? Class.forName(className, false, contextLoader)
                        : probe.read(() -> Class.forName(className, false, contextLoader));
            } catch (ClassNotFoundException ignored) {
                // The provider loader is the same fallback used by SocketFetcher.
            }
        }
        if (probe != null) {
            probe.requireActiveSetup();
        }
        return Class.forName(className, false, AngusSocketFactories.class.getClassLoader());
    }
}
