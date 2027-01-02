package org.simplejavamail.internal.config;

import org.jetbrains.annotations.ApiStatus;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/** One spelling for the relay's SHA-256 SPKI fingerprint across Java, configuration and provider reports. */
@ApiStatus.Internal
public final class ServerPublicKeyPins {
    private static final String PREFIX = "sha256/";
    private static final String INVALID = "Supply a complete server public key pin as sha256/ followed by a Base64-encoded SHA-256 fingerprint.";

    private ServerPublicKeyPins() { }

    public static Set<String> parse(final Object input) {
        // withConfig() feeds the already parsed, immutable set back through the same schema.
        if (input instanceof Set<?>) {
            return checked((Set<?>) input);
        }
        if (!(input instanceof String)) {
            throw new IllegalArgumentException(INVALID);
        }
        return checked(Arrays.asList(((String) input).split(";", -1)));
    }

    public static Set<String> fromStrings(final String[] pins) {
        return checked(Arrays.asList(requireNonNull(pins, "pins")));
    }

    private static Set<String> checked(final Iterable<?> pins) {
        final Set<String> accepted = new LinkedHashSet<>();
        for (Object value : pins) {
            requireNonNull(value, "pin");
            if (!(value instanceof String)) {
                throw new IllegalArgumentException(INVALID);
            }
            accepted.add(validate((String) value));
        }
        return immutablePins(accepted);
    }

    public static String validate(final String pin) {
        if (!pin.startsWith(PREFIX) || pin.length() != PREFIX.length() + 44) {
            throw new IllegalArgumentException(INVALID);
        }
        final byte[] digest;
        try {
            digest = Base64.getDecoder().decode(pin.substring(PREFIX.length()));
        } catch (IllegalArgumentException malformed) {
            throw new IllegalArgumentException(INVALID);
        }
        if (digest.length != 32 || !encode(digest).equals(pin)) {
            throw new IllegalArgumentException(INVALID);
        }
        return pin;
    }

    public static Set<String> fromCertificates(final X509Certificate[] certificates) {
        final Set<String> pins = new LinkedHashSet<>();
        for (X509Certificate certificate : requireNonNull(certificates, "certificates")) {
            pins.add(fingerprint(requireNonNull(certificate, "certificate")));
        }
        return immutablePins(pins);
    }

    private static Set<String> immutablePins(final Set<String> pins) {
        if (pins.isEmpty()) {
            throw new IllegalArgumentException("Supply at least one relay key or call clearServerPublicKeyPins() explicitly.");
        }
        return Collections.unmodifiableSet(pins);
    }

    /** X.509 encodes the public key as SubjectPublicKeyInfo. Hashing the certificate would also bind its renewal date. */
    public static String fingerprint(final X509Certificate certificate) {
        return fingerprint(certificate, Supplier::get);
    }

    /** Certificate and key implementations can run provider code on each access. */
    @FunctionalInterface
    public interface KeyReader {
        <T> T read(Supplier<T> lookup);
    }

    public static String fingerprint(final X509Certificate certificate, final KeyReader reader) {
        final PublicKey key = reader.read(certificate::getPublicKey);
        final byte[] encoded = key != null && "X.509".equalsIgnoreCase(reader.read(key::getFormat)) ? reader.read(key::getEncoded) : null;
        if (encoded == null || encoded.length == 0) {
            throw new IllegalArgumentException("Cannot read the server certificate's X.509 public key encoding.");
        }
        try {
            return encode(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("Server public key pinning requires SHA-256.", unavailable);
        }
    }

    private static String encode(final byte[] digest) {
        return PREFIX + Base64.getEncoder().encodeToString(digest);
    }
}
