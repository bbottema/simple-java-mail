package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;

import java.io.Serializable;
import java.util.List;

/**
 * Check each endpoint’s findings before enabling a cluster. One healthy relay can coexist with a second
 * relay that rejects the same account or address.
 * @param <T> the kind of report requested for each destination
 * @see SmtpProbe.Sync#allRoutes()
 */
public interface MailRouteReport<T> extends Serializable {
    /** Each captured destination, including those that could not be checked. */
    @NotNull List<MailRouteResult<T>> getRoutes();

    /**
     * Did the Mailer or its provider observe interruption of the inspection thread? This remains true
     * even if cleanup cleared the thread's interrupt status. If the interruption first occurs as the
     * initiating Mailer finishes, every individual finding in {@link #getRoutes()} can still be successful.
     *
     * @see SmtpConnectionReport#isInterrupted()
     * @see SmtpRecipientProbeReport#isInterrupted()
     */
    boolean isInterrupted();

    /**
     * Use this to decide whether the entire check passed. At least one route must have been checked,
     * every route must have succeeded and the inspection must have finished without interruption.
     */
    boolean isSuccessful();
}
