package org.simplejavamail.internal.util;

import org.jetbrains.annotations.ApiStatus;

import javax.net.ssl.SSLPeerUnverifiedException;

/** Only an actual comparison supplies this evidence for certificate-failure routing. */
@ApiStatus.Internal
public final class ServerPublicKeyMismatchException extends SSLPeerUnverifiedException {
    private static final long serialVersionUID = 1L;

    public static final String DESCRIPTION = "The SMTP relay presented a public key that does not match any configured pin. "
            + "Confirm the relay's key with its operator before updating the approved pins.";

    public ServerPublicKeyMismatchException() {
        super(DESCRIPTION);
    }
}
