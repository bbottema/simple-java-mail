package org.simplejavamail.api.mailer;

/** What the probe learned about the relay's public key. The connection or login can still fail after a match. */
public enum PublicKeyPinningStatus {
    /** This destination has no approved key list. The report can still show the observed key. */
    NOT_CONFIGURED,
    /** The relay presented one of the approved keys. */
    MATCHED,
    /** The relay presented a different key. The connection was rejected. */
    MISMATCHED,
    /** The provider could not establish or report a comparison. */
    UNAVAILABLE
}
