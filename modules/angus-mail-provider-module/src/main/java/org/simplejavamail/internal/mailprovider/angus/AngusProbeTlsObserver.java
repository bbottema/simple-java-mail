package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.Session;
import org.eclipse.angus.mail.util.PropUtil;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.PublicKeyPinningStatus;
import org.simplejavamail.api.mailer.SmtpTlsDetails;
import org.simplejavamail.internal.config.ServerPublicKeyPins;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;

/** Observes the supported post-handshake hook on a private Session without replacing its verification decisions. */
final class AngusProbeTlsObserver {
    /** Bounds diagnostic output only; certificate verification still receives the full certificate. */
    private static final int MAX_REPORTED_PEER_IDENTITIES = 32;
    private final boolean identityCheckEnabled;
    private final boolean unavailable;
    private SmtpTlsDetails details;
    private boolean peerIdentitiesTruncated;
    private boolean missingMetadata;
    private boolean keyMismatch;

    AngusProbeTlsObserver(final Session session, final String protocol) {
        this(session, protocol, new ProbeInterruption());
    }

    AngusProbeTlsObserver(final Session session, final String protocol, final ProbeInterruption interruption) {
        final Properties properties = session.getProperties();
        final String prefix = "mail." + protocol + ".ssl.";
        identityCheckEnabled = interruption.read(() -> PropUtil.getBooleanProperty(properties, prefix + "checkserveridentity", true));
        final Object configured = interruption.read(() -> properties.get(prefix + "hostnameverifier"));
        final String configuredClass = interruption.read(() -> properties.getProperty(prefix + "hostnameverifier.class"));
        unavailable = configured == null && configuredClass != null && !configuredClass.isEmpty();
        if (!unavailable && (configured == null || configured instanceof HostnameVerifier)) {
            final AngusServerPublicKeyVerifier pinning = configured instanceof AngusServerPublicKeyVerifier
                    ? (AngusServerPublicKeyVerifier) configured : null;
            final HostnameVerifier delegate = pinning == null ? (HostnameVerifier) configured : pinning.applicationVerifier();
            final HostnameVerifier observer = (host, tls) -> verify(host, tls, delegate, pinning, interruption);
            interruption.replace(properties, prefix + "hostnameverifier", configured, observer);
        }
    }

    private boolean verify(final String host, final SSLSession tls, @Nullable final HostnameVerifier delegate,
            @Nullable final AngusServerPublicKeyVerifier pinning, final ProbeInterruption interruption) {
        reset();
        Boolean accepted = null;
        X509Certificate leaf = null;
        String fingerprint = null;
        PublicKeyPinningStatus status = pinning == null ? PublicKeyPinningStatus.NOT_CONFIGURED : PublicKeyPinningStatus.UNAVAILABLE;
        try {
            if (delegate != null) {
                accepted = interruption.read(() -> delegate.verify(host, tls));
                if (!accepted) { return false; }
            }
            // A required check is independent of optional metadata and must use the same key that the report describes.
            if (pinning != null) {
                leaf = AngusServerPublicKeyVerifier.peer(tls, interruption);
                fingerprint = AngusServerPublicKeyVerifier.fingerprint(leaf, interruption);
                status = pinning.status(fingerprint);
                keyMismatch = status == PublicKeyPinningStatus.MISMATCHED;
                pinning.check(status);
            }
            return true;
        } finally {
            interruption.observe();
            captureDetails(tls, accepted, leaf, fingerprint, status, interruption);
        }
    }

    private void captureDetails(final SSLSession tls, @Nullable final Boolean accepted, @Nullable final X509Certificate verified,
            @Nullable final String fingerprint, final PublicKeyPinningStatus status, final ProbeInterruption interruption) {
        try {
            final boolean optional = status == PublicKeyPinningStatus.NOT_CONFIGURED || Boolean.FALSE.equals(accepted);
            final X509Certificate leaf = optional
                    ? AngusServerPublicKeyVerifier.leaf(interruption.readWhileActive(tls::getPeerCertificates)) : verified;
            final String observed = optional ? optionalFingerprint(leaf, interruption) : fingerprint;
            final List<String> identities = peerIdentities(leaf, interruption);
            final int reportedIdentityCount = Math.min(identities.size(), MAX_REPORTED_PEER_IDENTITIES);
            details = SmtpTlsDetails.builder()
                    .protocol(interruption.readWhileActive(tls::getProtocol))
                    .cipherSuite(interruption.readWhileActive(tls::getCipherSuite))
                    .peerIdentities(identities.subList(0, reportedIdentityCount))
                    .serverIdentityCheckEnabled(identityCheckEnabled)
                    .customHostnameVerifierAccepted(accepted)
                    .serverPublicKeyPin(observed)
                    .publicKeyPinningStatus(status)
                    .build();
            peerIdentitiesTruncated = identities.size() > MAX_REPORTED_PEER_IDENTITIES;
        } catch (RuntimeException | SSLPeerUnverifiedException unavailableMetadata) {
            // The verification verdict belongs to this handshake even if a report cannot be assembled.
            missingMetadata = true;
        }
    }

    @Nullable
    private static String optionalFingerprint(@Nullable final X509Certificate certificate, final ProbeInterruption interruption) {
        if (certificate == null) { return null; }
        try {
            return ServerPublicKeyPins.fingerprint(certificate, interruption::readOptionalKey);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private List<String> peerIdentities(@Nullable final X509Certificate certificate, final ProbeInterruption interruption) {
        final List<String> identities = new ArrayList<>();
        if (certificate == null) { return identities; }
        try {
            identities.add(interruption.readWhileActive(certificate::getSubjectX500Principal).getName());
            final Collection<List<?>> alternatives = interruption.readWhileActive(certificate::getSubjectAlternativeNames);
            if (alternatives != null) {
                final var iterator = interruption.readWhileActive(alternatives::iterator);
                while (interruption.readWhileActive(iterator::hasNext)) {
                    final List<?> alternative = interruption.readWhileActive(iterator::next);
                    if (interruption.readWhileActive(alternative::size) < 2) { continue; }
                    final Object type = interruption.readWhileActive(() -> alternative.get(0));
                    if (!Integer.valueOf(2).equals(type) && !Integer.valueOf(7).equals(type)) { continue; }
                    final Object value = interruption.readWhileActive(() -> alternative.get(1));
                    if (value instanceof String) {
                        identities.add((String) value);
                        // One extra identity distinguishes an exactly full list from a truncated one.
                        if (identities.size() > MAX_REPORTED_PEER_IDENTITIES) {
                            return identities;
                        }
                    }
                }
            }
        } catch (RuntimeException | CertificateParsingException missingNames) {
            missingMetadata = true;
        }
        return identities;
    }

    boolean keyMismatch() { return keyMismatch; }

    void reset() {
        details = null;
        keyMismatch = false;
        missingMetadata = false;
        peerIdentitiesTruncated = false;
    }

    SmtpTlsDetails getDetails() { return details; }

    List<String> getWarnings() {
        if (unavailable) {
            return List.of("TLS metadata is unavailable because the configured hostname-verifier class was left unchanged.");
        }
        if (missingMetadata) {
            return List.of("Some TLS details were unavailable during this connection check.");
        }
        if (peerIdentitiesTruncated) {
            return List.of("Only the first " + MAX_REPORTED_PEER_IDENTITIES + " certificate identities are shown; additional names were omitted.");
        }
        return List.of();
    }
}
