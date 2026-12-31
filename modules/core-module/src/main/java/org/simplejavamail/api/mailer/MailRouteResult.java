package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.Serializable;
import java.util.Optional;

/**
 * Read one route’s findings. Two accounts can use the same host and port. Use the stage and the
 * position in this inspection to tell their results apart.
 * @param <T> the envelope or diagnostic report for this destination
 */
public interface MailRouteResult<T> extends Serializable {
    /** One for the primary group, two for its failover group, and so on. */
    int getStage();

    /** The configured Mailer name, when supplied. */
    @Nullable String getConfiguredName();

    /** The configured server, when known. */
    @Nullable String getSmtpHost();

    /** The configured port, when known. */
    @Nullable Integer getSmtpPort();

    /** The findings for this destination. A probe report can itself describe a refusal or a failed connection. */
    @NotNull Optional<T> getResult();

    /** Why this route could not produce a result, for example if the Mailer closed during inspection. */
    @Nullable String getFailureDescription();
}
