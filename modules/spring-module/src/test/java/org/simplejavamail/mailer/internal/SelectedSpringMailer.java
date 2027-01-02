package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.Mailer;

/** Inspect the actual private destination of the Spring bean without opening a connection. */
public final class SelectedSpringMailer {
    private SelectedSpringMailer() { }

    public static Mailer failoverOf(final Mailer primary) {
        return ((MailerImpl) primary).failoverMailer();
    }
}
