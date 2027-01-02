package org.simplejavamail.api.mailer.spi;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;

/**
 * Optional ServiceLoader boundary for inspecting a fresh SMTP connection without sending or borrowing a pool lease.
 * Separate from submission and abort adapters: inspecting a connection does not extend either send contract.
 * Register the implementation in {@code META-INF/services/org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter}
 * on the classpath, or with a {@code provides ... with ...} declaration in its module descriptor.
 * Registrations are cached per thread-context class loader; each probe invokes the registered constructor or provider factory again.
 */
public interface SmtpConnectionProbeAdapter {
    /** Match only providers whose connection semantics this adapter preserves, not arbitrary subclasses. */
    boolean supportsProvider(@NotNull Provider provider);

    /**
     * Return true only if both kinds of probe preserve the selected provider's server public key check
     * on every TLS connection, before login or recipient commands. Otherwise a pinned probe stays offline.
     * @see MailTransportLifecycleAdapter#configureServerPublicKeyPinning
     */
    default boolean supportsServerPublicKeyPinning() { return false; }

    /**
     * The supplied Session is private to this probe. It already contains the selected authentication policy and
     * credential bridge; do not substitute another provider or copy it again. Create and close one dedicated transport,
     * invoke the connector exactly once, and return safe partial facts on connection/cleanup failure.
     * The connector retains the library's regular password/OAuth2 behavior without making this module resolve tokens.
     * <p>
     * Omit unavailable optional facts and explain the limitation in the report's warnings. In particular, an unavailable
     * EHLO reply is an absent snapshot, not an empty snapshot claiming the server advertised no extensions.
     * A successful connection can still have unavailable capability or TLS details. Record the requested
     * authentication setting and report a successful login only when the relay confirmed it.
     * Report values escape display text, but do not recognize arbitrary secrets: never copy raw exception messages,
     * credentials or AUTH exchanges into them.
     * <p>
     * If this check is interrupted, tell the {@link Connector#reportInterruption() connector} promptly and
     * set {@code interrupted(true)} on the report. The Mailer also honors a stop recorded only on the report.
     * Keep any earlier failure, even when the thread was interrupted while closing the transport.
     */
    @NotNull
    SmtpConnectionReport probe(@NotNull Session session, boolean authenticate, @NotNull Connector connector);

    /** Opt in only if the adapter can stop before DATA or BDAT and preserve independent recipient replies. */
    default boolean supportsRecipientProbe() { return false; }

    /**
     * Use the same dedicated connection and cleanup rules as {@link #probe}. Resolve the sender from the
     * supplied envelope, provider settings and optional message From address. Validate all command arguments.
     * Return one {@link SmtpRecipientProbeReport.RecipientResult} per supplied mailbox in the same order,
     * including repeated addresses. Keep unanswered commands and addresses you never reached in their original
     * positions. A missing or reordered entry makes the probe unsuccessful.
     * Preserve partial replies and stop before uploading content. Supply safe descriptions without addresses,
     * credentials, identifiers or raw server text.
     * <p>
     * An interrupted setup belongs on the embedded connection report. If the connection completed
     * and the thread was interrupted during a recipient command or cleanup, set {@code interrupted(true)}
     * only on the recipient report. Keep every observed reply in either case.
     *
     * @see SmtpRecipientProbeReport#isInterrupted()
     *
     * @param legacySmtpContentSupport Whether this destination permits trying unchanged UTF-8 mailboxes when
     *        the relay omits SMTPUTF8. Follow the sending transport's encoding rules. This permission never
     *        adds an unadvertised parameter or relaxes requirements for submitter identity, DSN or TLS.
     * @see org.simplejavamail.api.mailer.config.ConnectionConfig.Builder#withLegacySmtpContentSupport(boolean)
     */
    @NotNull
    default SmtpRecipientProbeReport probeRecipients(@NotNull Session session, boolean authenticate, @NotNull Connector connector,
            @NotNull SmtpDeliveryEnvelope envelope, @Nullable String messageFrom, boolean legacySmtpContentSupport) {
        throw new UnsupportedOperationException("This provider only supports connection probes.");
    }

    /** Library-supplied connection action for one inspection. Do not retain it after returning the report. */
    @FunctionalInterface
    interface Connector {
        void connect(@NotNull Transport transport) throws MessagingException;

        /**
         * Tell the Mailer that the thread performing this inspection was interrupted. Report it as soon as
         * you observe it. For example, a socket can connect with its thread interrupted and the next
         * read can clear the flag. Check on entry to the read and again when it returns or throws.
         * If parsing a reply calls back into close, report any interruption before delegating the close.
         * Finish required cleanup and leave further checks unattempted. Preserve genuine failures even
         * when interrupted. A local decision to skip login supplies no evidence of a login failure.
         * An ordinary timeout or a signal on a different worker does not qualify. Existing connectors
         * may ignore this optional notification.
         */
        default void reportInterruption() { }
    }
}
