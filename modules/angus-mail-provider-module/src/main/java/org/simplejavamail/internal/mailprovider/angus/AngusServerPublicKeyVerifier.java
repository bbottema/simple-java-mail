package org.simplejavamail.internal.mailprovider.angus;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.PublicKeyPinningStatus;
import org.simplejavamail.internal.config.ServerPublicKeyPins;
import org.simplejavamail.internal.util.ServerPublicKeyMismatchException;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.io.UncheckedIOException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Set;

/** One immutable policy per destination. Angus calls it after the handshake on both sockets and engines. */
final class AngusServerPublicKeyVerifier implements HostnameVerifier {
    private final Set<String> pins;
    @Nullable private final HostnameVerifier applicationVerifier;

    AngusServerPublicKeyVerifier(final Set<String> pins, @Nullable final HostnameVerifier applicationVerifier) {
        this.pins = Set.copyOf(pins);
        this.applicationVerifier = applicationVerifier;
    }

    @Nullable
    HostnameVerifier applicationVerifier() {
        return applicationVerifier;
    }

    @Override
    public boolean verify(final String host, final SSLSession session) {
        if (applicationVerifier != null && !applicationVerifier.verify(host, session)) {
            return false;
        }
        check(status(fingerprint(peer(session, null), null)));
        return true;
    }

    PublicKeyPinningStatus status(@Nullable final String fingerprint) {
        if (fingerprint == null) { return PublicKeyPinningStatus.UNAVAILABLE; }
        return pins.contains(fingerprint) ? PublicKeyPinningStatus.MATCHED : PublicKeyPinningStatus.MISMATCHED;
    }

    void check(final PublicKeyPinningStatus status) {
        if (status == PublicKeyPinningStatus.MATCHED) { return; }
        if (status != PublicKeyPinningStatus.MISMATCHED) {
            // Returning false here would make Angus report a certificate mismatch and could authorize failover.
            throw new IllegalStateException("Cannot check the relay's public key pins. The TLS provider must expose the server's X.509 public key.");
        }
        // HostnameVerifier cannot throw a checked exception. Keep typed evidence through Angus and pool wrappers.
        throw new UncheckedIOException(new ServerPublicKeyMismatchException());
    }

    @Nullable
    static X509Certificate peer(final SSLSession session, @Nullable final ProbeInterruption probe) {
        try {
            final Certificate[] chain = probe == null ? session.getPeerCertificates() : probe.read(session::getPeerCertificates);
            return leaf(chain);
        } catch (SSLPeerUnverifiedException | RuntimeException unavailable) {
            return null;
        }
    }

    @Nullable
    static X509Certificate leaf(@Nullable final Certificate[] chain) {
        return chain != null && chain.length > 0 && chain[0] instanceof X509Certificate ? (X509Certificate) chain[0] : null;
    }

    @Nullable
    static String fingerprint(@Nullable final X509Certificate leaf, @Nullable final ProbeInterruption probe) {
        if (leaf == null) { return null; }
        try {
            return probe == null ? ServerPublicKeyPins.fingerprint(leaf) : ServerPublicKeyPins.fingerprint(leaf, probe::readKey);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }
}
