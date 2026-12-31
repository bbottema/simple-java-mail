package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailRouteResult;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpProbe;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.email.internal.InternalEmail;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/** Keep request choices on the caller's builder. Only immutable inputs travel to an executor. */
abstract class SmtpProbeRequest<B> implements SmtpProbe.Options<B> {
    final MailerImpl mailer;
    private boolean authenticate;
    @Nullable private String sender;

    SmtpProbeRequest(final MailerImpl mailer) {
        this.mailer = mailer;
    }

    abstract B self();

    /** @see SmtpProbe.Options#withAuthentication() */
    @Override
    public B withAuthentication() {
        authenticate = true;
        return self();
    }

    /** @see SmtpProbe.Options#withAuthentication() */
    @Override
    public B withoutAuthentication() {
        authenticate = false;
        return self();
    }

    /** @see SmtpProbe.Options#withAuthentication() */
    @Override
    public boolean isAuthenticationRequested() {
        return authenticate;
    }

    /** @see SmtpProbe.Options#withEnvelopeSender(String) */
    @Override
    @Nullable
    public String getEnvelopeSender() {
        return sender;
    }

    /** @see SmtpProbe.Options#withEnvelopeSender(String) */
    @Override
    public B withEnvelopeSender(final String address) {
        sender = requireNonNull(address, "address");
        return self();
    }

    /** @see SmtpProbe.Options#withEnvelopeSender(String) */
    @Override
    public B clearEnvelopeSender() {
        sender = null;
        return self();
    }

    final <C, R> SmtpProbe<C, R> targets(final Function<DeliveryRoute.Inspection<SmtpConnectionReport>, C> connections,
            final Function<DeliveryRoute.Inspection<SmtpRecipientProbeReport>, R> recipients) {
        return new Targets<>(authenticate, sender, connections, recipients);
    }

    /** One execution on one thread. Cleanup can clear the thread flag but cannot undo an observation. */
    static final class Interruption implements AutoCloseable {
        // Capturing the route list can already call a supplied Session's Properties.
        private boolean observed = Thread.currentThread().isInterrupted();

        void record() {
            observed = true;
        }

        boolean observe() {
            observed |= Thread.currentThread().isInterrupted();
            return observed;
        }

        /** Read the earlier observations without sampling the worker again. */
        boolean wasObserved() {
            return observed;
        }

        /** A successful lookup can return interrupted. The next lookup may clear that evidence. */
        <T> T read(final Supplier<T> lookup) {
            observe();
            try {
                return lookup.get();
            } finally {
                observe();
            }
        }

        @Override public void close() {
            if (observed && !Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
            }
        }
    }

    final <T> T run(final DeliveryRoute.Inspection<T> check) {
        try (Interruption interruption = new Interruption()) {
            return check.inspect(DeliveryRoute.direct(mailer), interruption);
        }
    }

    static final class Sync extends SmtpProbeRequest<SmtpProbe.Sync> implements SmtpProbe.Sync {
        Sync(final MailerImpl mailer) { super(mailer); }
        @Override SmtpProbe.Sync self() { return this; }

        private SmtpProbe<SmtpConnectionReport, SmtpRecipientProbeReport> single() {
            return targets(this::run, this::run);
        }

        @Override public SmtpConnectionReport connection() { return single().connection(); }
        @Override public SmtpRecipientProbeReport recipients(final Email email) { return single().recipients(email); }
        @Override public SmtpRecipientProbeReport recipients(final SmtpDeliveryEnvelope envelope) { return single().recipients(envelope); }
        @Override public SmtpRecipientProbeReport recipients(final List<Recipient> list) { return single().recipients(list); }

        @Override
        public SmtpProbe<MailRouteReport<SmtpConnectionReport>, MailRouteReport<SmtpRecipientProbeReport>> allRoutes() {
            return targets(this::connections, this::recipientsOnRoutes);
        }
    }

    static final class Async extends SmtpProbeRequest<SmtpProbe.Async> implements SmtpProbe.Async {
        Async(final MailerImpl mailer) { super(mailer); }
        @Override SmtpProbe.Async self() { return this; }

        private SmtpProbe<CompletableFuture<SmtpConnectionReport>, CompletableFuture<SmtpRecipientProbeReport>> single() {
            return targets(this::schedule, this::schedule);
        }

        private <T> CompletableFuture<T> schedule(final DeliveryRoute.Inspection<T> check) {
            return mailer.scheduleConnectionCheck("probing", () -> run(check));
        }

        @Override public CompletableFuture<SmtpConnectionReport> connection() { return single().connection(); }
        @Override public CompletableFuture<SmtpRecipientProbeReport> recipients(final Email email) { return single().recipients(email); }
        @Override public CompletableFuture<SmtpRecipientProbeReport> recipients(final SmtpDeliveryEnvelope envelope) { return single().recipients(envelope); }
        @Override public CompletableFuture<SmtpRecipientProbeReport> recipients(final List<Recipient> list) { return single().recipients(list); }

        @Override
        public SmtpProbe<CompletableFuture<MailRouteReport<SmtpConnectionReport>>,
                CompletableFuture<MailRouteReport<SmtpRecipientProbeReport>>> allRoutes() {
            return targets(check -> mailer.scheduleConnectionCheck("probing", () -> connections(check)),
                    check -> mailer.scheduleConnectionCheck("probing", () -> recipientsOnRoutes(check)));
        }
    }

    final MailRouteReport<SmtpConnectionReport> connections(final DeliveryRoute.Inspection<SmtpConnectionReport> check) {
        return all(check, SmtpConnectionReport::isSuccessful);
    }

    final MailRouteReport<SmtpRecipientProbeReport> recipientsOnRoutes(final DeliveryRoute.Inspection<SmtpRecipientProbeReport> check) {
        return all(check, SmtpRecipientProbeReport::isSuccessful);
    }

    private <T> MailRouteReport<T> all(final DeliveryRoute.Inspection<T> check, final Predicate<T> successful) {
        try (Interruption interruption = new Interruption()) {
            final var routes = mailer.inspectAllRoutes(() -> DeliveryRoute.inspect(mailer, check, interruption));
            // Releasing the initiating Mailer can still block after the last destination has returned.
            return new Aggregate<>(routes, successful, interruption.observe());
        }
    }

    private static final class Aggregate<T> implements MailRouteReport<T> {
        private static final long serialVersionUID = 1L;
        private final List<MailRouteResult<T>> routes;
        private final boolean interrupted;
        private final boolean successful;

        private Aggregate(final List<MailRouteResult<T>> routes, final Predicate<T> success, final boolean interrupted) {
            this.routes = routes;
            this.interrupted = interrupted;
            successful = !interrupted && !routes.isEmpty()
                    && routes.stream().allMatch(route -> route.getResult().filter(success).isPresent());
        }

        @Override public List<MailRouteResult<T>> getRoutes() { return routes; }
        @Override public boolean isInterrupted() { return interrupted; }
        @Override public boolean isSuccessful() { return successful; }
    }

    @RequiredArgsConstructor
    private static final class Targets<C, R> implements SmtpProbe<C, R> {
        private final boolean authenticate;
        @Nullable private final String sender;
        private final Function<DeliveryRoute.Inspection<SmtpConnectionReport>, C> connections;
        private final Function<DeliveryRoute.Inspection<SmtpRecipientProbeReport>, R> recipients;

        @Override
        public C connection() {
            return connections.apply((route, interruption) -> route.probe(interruption,
                    () -> SmtpConnectionProbe.probe(route.destination.getSession(), route.destination.getOperationalConfig(), authenticate, interruption),
                    SmtpConnectionProbe::interrupted));
        }

        @Override
        public R recipients(final Email email) {
            requireNonNull(email, "email");
            return recipients.apply((route, interruption) -> route.probe(interruption,
                    () -> checkEmail(route, email, interruption), SmtpConnectionProbe::interrupted));
        }

        private SmtpRecipientProbeReport checkEmail(final DeliveryRoute route, final Email email, final Interruption interruption) {
            final Email resolved;
            final SmtpDeliveryEnvelope envelope;
            try {
                resolved = route.metadata(email, interruption);
                envelope = route.destination.intendedEnvelope(resolved, interruption::read);
                interruption.observe();
            } catch (MessagingException | IllegalArgumentException | MailException invalid) {
                return failed(route, null, interruption, DeliveryRoute.describeFailure(invalid, interruption));
            }
            if (sender != null && !sender.equals(envelope.getSender())) {
                final var lock = route.lockedSenderProperty();
                if (lock.isPresent()) {
                    return failed(route, envelope, interruption, "The probe sender conflicts with the address fixed by " + lock.get()
                            + ". Omit withEnvelopeSender() to use the configured address.");
                }
            }

            // An exact EML can have an unreadable From header and a perfectly usable delivery list.
            final String from;
            try {
                from = fallbackSender(route.destination, envelope, resolved, interruption);
                interruption.observe();
            } catch (MessagingException | IllegalArgumentException unreadable) {
                interruption.observe();
                return failed(route, envelope, interruption, "Cannot read the return mailbox from the original From or Sender header. "
                        + "Use withEnvelopeSender(...) to specify the return mailbox for this check.");
            }
            return check(route.destination, envelope, from, interruption);
        }

        private SmtpRecipientProbeReport failed(final DeliveryRoute route, @Nullable final SmtpDeliveryEnvelope envelope,
                final Interruption interruption, final String description) {
            return SmtpConnectionProbe.failed(route.destination.getSession(), route.destination.getOperationalConfig(),
                    authenticate, envelope, description, interruption);
        }

        @Override
        public R recipients(final List<Recipient> list) {
            return recipients(SmtpDeliveryEnvelope.builder().withRecipients(list).build());
        }

        @Nullable
        private String fallbackSender(final MailerImpl destination, final SmtpDeliveryEnvelope envelope,
                final Email resolved, final Interruption interruption) throws MessagingException {
            if (sender != null || envelope.getSender() != null) {
                return null;
            }
            final var session = destination.getSession();
            final String protocol = interruption.read(() -> session.getProperty("mail.transport.protocol"));
            final String configured = interruption.read(() -> session.getProperty("mail." + protocol + ".from"));
            if (configured != null && !configured.isEmpty()) {
                return null;
            }
            return InternalEmail.requireInternalEmail(resolved).messageFrom(session);
        }

        @Override
        public R recipients(final SmtpDeliveryEnvelope envelope) {
            requireNonNull(envelope, "envelope");
            return recipients.apply((route, interruption) -> route.probe(interruption,
                    () -> check(route.destination, envelope, null, interruption), SmtpConnectionProbe::interrupted));
        }

        private SmtpRecipientProbeReport check(final MailerImpl destination, final SmtpDeliveryEnvelope envelope,
                @Nullable final String from, final Interruption interruption) {
            final SmtpDeliveryEnvelope sample = sender == null ? envelope : envelope.toBuilder().withSender(sender).build();
            return SmtpConnectionProbe.recipients(destination.getSession(), destination.getOperationalConfig(), authenticate, sample, from, interruption);
        }
    }
}
