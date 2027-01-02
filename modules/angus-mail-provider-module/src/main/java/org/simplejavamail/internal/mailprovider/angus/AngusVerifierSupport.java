package org.simplejavamail.internal.mailprovider.angus;

import org.eclipse.angus.mail.util.SocketFetcher;

import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Properties;

/** Test the loaded Angus verifier contract once. Older versions accept the same settings but ignore the verifier. */
final class AngusVerifierSupport {
    private static final boolean SUPPORTED = verifiesPeer();

    private AngusVerifierSupport() { }

    static boolean isSupported() { return SUPPORTED; }

    private static boolean verifiesPeer() {
        // Exercise only the TLS upgrade on an inert socket. No network, Session or application factory is involved.
        final Properties settings = new Properties();
        final String prefix = "mail.verifiercheck";
        final IOException veto = new IOException("Verifier called");
        settings.put(prefix + ".ssl.socketFactory", new LocalFactory());
        settings.put(prefix + ".ssl.hostnameverifier", (HostnameVerifier) (host, peer) -> {
            throw new java.io.UncheckedIOException(veto);
        });
        try (Socket local = new Socket();
             Socket ignored = SocketFetcher.startTLS(local, "localhost", settings, prefix)) {
            return false;
        } catch (IOException | RuntimeException | LinkageError failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause == veto) { return true; }
            }
            return false;
        }
    }

    private static final class LocalFactory extends SSLSocketFactory {
        @Override public Socket createSocket(Socket socket, String host, int port, boolean autoClose) { return new LocalTlsSocket(); }
        @Override public String[] getDefaultCipherSuites() { return new String[0]; }
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
        @Override public Socket createSocket(String host, int port) throws IOException { throw new IOException(); }
        @Override public Socket createSocket(InetAddress host, int port) throws IOException { throw new IOException(); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException { throw new IOException(); }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException { throw new IOException(); }
    }

    private static final class LocalTlsSocket extends SSLSocket {
        @Override public String[] getSupportedCipherSuites() { return new String[0]; }
        @Override public String[] getEnabledCipherSuites() { return new String[0]; }
        @Override public void setEnabledCipherSuites(String[] suites) { }
        @Override public String[] getSupportedProtocols() { return new String[]{"TLSv1.3"}; }
        @Override public String[] getEnabledProtocols() { return getSupportedProtocols(); }
        @Override public void setEnabledProtocols(String[] protocols) { }
        @Override public SSLSession getSession() { return null; }
        @Override public void addHandshakeCompletedListener(HandshakeCompletedListener listener) { }
        @Override public void removeHandshakeCompletedListener(HandshakeCompletedListener listener) { }
        @Override public void startHandshake() { }
        @Override public void setUseClientMode(boolean mode) { }
        @Override public boolean getUseClientMode() { return true; }
        @Override public void setNeedClientAuth(boolean need) { }
        @Override public boolean getNeedClientAuth() { return false; }
        @Override public void setWantClientAuth(boolean want) { }
        @Override public boolean getWantClientAuth() { return false; }
        @Override public void setEnableSessionCreation(boolean flag) { }
        @Override public boolean getEnableSessionCreation() { return false; }
    }
}
