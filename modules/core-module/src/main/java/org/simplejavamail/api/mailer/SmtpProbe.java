package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Check a relay before you enable a customer’s account. Choose connection details alone or include a sample
 * of delivery addresses. Each call opens a fresh connection, even with logging-only sending enabled.
 * Recipient checks disclose the sender and delivery addresses to the relay, then reset without uploading content.
 * A server can defer its decision until a real submission.
 * <p>
 * If you have enabled {@link org.simplejavamail.api.mailer.config.ConnectionConfig.Builder#withLegacySmtpContentSupport(boolean)
 * legacy SMTP content support} for a relay, Angus can try an address such as {@code josé@example.org} even when
 * that relay omits SMTPUTF8. Each destination uses its own setting. The Session must still support UTF-8 encoding.
 * <p>
 * Run checks in sequence. For example, let a token supplier return before asking another server about its credentials.
 * If you borrow a pooled connection, run the probe before borrowing it or after returning it. Even a fresh
 * probe can be waiting its turn behind a connection test that needs the borrowed connection.
 * If you supply custom Session settings, let the Mailer finish reading them before starting a probe.
 * Even an offline preview can be reading settings that the probe needs.
 * <p>
 * A probe throws {@link IllegalStateException} if its thread is already running a check, holding a pooled
 * connection, handling a pool callback or reading route or preparation settings. This applies across Mailers.
 * An asynchronous probe reports the refusal through its future if the executor runs it inline.
 * <p>
 * If the calling thread is interrupted before a single synchronous check starts, it throws
 * {@link java.util.concurrent.CancellationException}. An all-route check keeps earlier findings
 * and identifies the destinations it skipped.
 * <p>
 * Suppose a worker stops just as the relay refuses a login. You can see both facts on the report.
 * Read {@link SmtpConnectionReport#isInterrupted()} or {@link SmtpRecipientProbeReport#isInterrupted()}
 * alongside the failure and any replies. If you checked every relay, also read
 * {@link MailRouteReport#isInterrupted()}. The worker may have finished the last check before it stopped.
 * <p>
 * Once the Mailer or its provider notices an interruption, it finishes cleanup, skips later destinations
 * and restores the interrupt status on the thread performing the check. For asynchronous checks this is
 * the worker. Cancelling the returned future alone does not interrupt that worker.
 * <p>
 * Allow time for a reply already on its way. The read can still take until the configured timeout.
 * For example, if you interrupt a check while a SOCKS proxy answers its login request, the check
 * can read the reply and close without asking the proxy to open a connection to the relay.
 * A local stop can leave the failure phase empty. A refusal already received still counts.
 * <p>
 * If you enable socket-factory fallback, Angus may try another connection to the same relay before
 * it returns control. Once Simple Java Mail sees the interruption, it skips further diagnostic
 * commands and leaves the remaining relays alone.
 *
 * @param <C> the connection result or its future
 * @param <R> the recipient result or its future
 * @see Mailer.Sync#probe()
 * @see Mailer.Async#probe()
 */
public interface SmtpProbe<C, R> {
    /**
     * Inspect greeting, capabilities and TLS. If you request authentication, the report also tells you whether
     * the configured login succeeded. For a supplied Session, declare {@code mail.transport.protocol}.
     * Unsupported providers and a CustomMailer return an unsupported report without connecting.
     */
    @NotNull C connection();

    /**
     * Check where this Email would go using each inspected Mailer’s rules, including mandatory archive copies.
     * An exact Email uses its explicit delivery instructions and compatible locks. A different route can produce
     * a different answer. The report includes connection details from this same check.
     * @see Mailer#previewDeliveryRoutes(Email)
     */
    @NotNull R recipients(@NotNull Email email);

    /**
     * Check a saved delivery envelope with its own options. The list you supply is the complete diagnostic sample.
     * Calling {@link Options#withEnvelopeSender(String)} replaces the saved sender for this check alone.
     * Message templates and message locks apply only to the Email overload. Connection restrictions always apply.
     */
    @NotNull R recipients(@NotNull SmtpDeliveryEnvelope envelope);

    /**
     * Isolate one address or check a list, including any individual notification choices.
     * For example, try a warehouse mailbox even if every outgoing invoice requires an archive copy.
     * Build the sample with {@code mail.recipientsBuilder()}.
     * If the provider has no sender configured, call {@link Options#withEnvelopeSender(String)} first.
     * @see #recipients(SmtpDeliveryEnvelope)
     */
    @NotNull R recipients(@NotNull List<Recipient> recipients);

    /** Options for one probe request. Use a fresh builder for each independent caller. */
    interface Options<B> {
        /**
         * Test the Mailer’s configured credentials, including its authenticator or token supplier.
         * By default the probe skips SMTP authentication. TLS client certificates and proxy credentials still apply.
         * @return this builder
         */
        @NotNull B withAuthentication();

        /** @see #withAuthentication() */
        @NotNull B withoutAuthentication();

        /** @see #withAuthentication() */
        boolean isAuthenticationRequested();

        /**
         * Choose the return mailbox to present during recipient checks. This is useful when checking a list alone
         * or trying a different return address with a saved envelope.
         * Omit it to use the available envelope, provider and message sender settings. If no reliable sender can
         * be determined, the report explains how to supply one. A locked Email sender remains binding.
         * @return this builder
         */
        @NotNull B withEnvelopeSender(@NotNull String address);

        /** @see #withEnvelopeSender(String) */
        @Nullable String getEnvelopeSender();

        /** @see #withEnvelopeSender(String) */
        @NotNull B clearEnvelopeSender();
    }

    /** Run a check on the calling thread. */
    interface Sync extends Options<Sync>, SmtpProbe<SmtpConnectionReport, SmtpRecipientProbeReport> {
        /**
         * Inspect every cluster member and failover destination in turn, including those awaiting recovery.
         * A recipient check discloses addresses to every inspected endpoint. Each result describes its own exchange.
         */
        @NotNull SmtpProbe<MailRouteReport<SmtpConnectionReport>, MailRouteReport<SmtpRecipientProbeReport>> allRoutes();
    }

    /** Submit each check to this Mailer’s executor. */
    interface Async extends Options<Async>, SmtpProbe<CompletableFuture<SmtpConnectionReport>, CompletableFuture<SmtpRecipientProbeReport>> {
        /** @see Sync#allRoutes() */
        @NotNull SmtpProbe<CompletableFuture<MailRouteReport<SmtpConnectionReport>>,
                CompletableFuture<MailRouteReport<SmtpRecipientProbeReport>>> allRoutes();
    }
}
