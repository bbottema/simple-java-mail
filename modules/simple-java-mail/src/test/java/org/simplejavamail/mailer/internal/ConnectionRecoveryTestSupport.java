package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.Mailer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** Waits for the client's published failure, rather than the peer observing a closed socket. */
public final class ConnectionRecoveryTestSupport {
    private ConnectionRecoveryTestSupport() {
    }

    public static void awaitBackgroundFailure(final Mailer mailer) throws InterruptedException {
        final DestinationConnectionObserver observer = ((MailerImpl) mailer).connectionObserver();
        final long deadline = System.nanoTime() + SECONDS.toNanos(5);
        while (observer.isBackgroundConnectionAllowed() && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(observer.isBackgroundConnectionAllowed()).as("client published its background connection failure").isFalse();
    }
}
