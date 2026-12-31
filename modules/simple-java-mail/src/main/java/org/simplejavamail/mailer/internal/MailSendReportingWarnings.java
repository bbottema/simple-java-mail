package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;
import java.util.UUID;

/** One instance per initiating Mailer. Remember the kinds already reported, never a send or an exception. */
final class MailSendReportingWarnings {
    private static final Logger LOGGER = LoggerFactory.getLogger(MailSendReportingWarnings.class);

    enum Detail {
        MESSAGE_ID("the message ID"),
        CONNECTION("connection details"),
        HISTORY("submission history"),
        DIAGNOSTICS("send timings"),
        PROGRESS("send progress"),
        TELEMETRY("telemetry details");

        private final String description;

        Detail(final String description) {
            this.description = description;
        }
    }

    private final EnumSet<Detail> reported = EnumSet.noneOf(Detail.class);

    static void traceTransportClose(final Logger logger) {
        try {
            logger.trace("closing transport");
        } catch (RuntimeException ignored) {
            // A trace must never prevent disposal or replace its result.
        }
    }

    static void observerFailure(final Logger logger, final String message, final RuntimeException failure) {
        try {
            logger.warn(message, failure);
        } catch (RuntimeException ignored) {
            // A failed appender cannot prevent another observer from receiving the same notification.
        }
    }

    void unavailable(final Detail detail, @Nullable final UUID observationId) {
        synchronized (reported) {
            if (!reported.add(detail)) {
                return;
            }
        }
        // A provider exception may contain message content or a connection URL.
        try {
            LOGGER.warn("Could not collect {} for observation {}. This does not change the send result. "
                    + "Check the submission receipt before considering a retry. Further warnings of this kind "
                    + "are suppressed for this Mailer.", detail.description, observationId);
        } catch (RuntimeException ignored) {
            // An application logging failure must not change the result either.
        }
    }
}
