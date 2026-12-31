package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import lombok.Builder;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.MailRouteResult;
import org.simplejavamail.config.ConfigLoader.Property;
import org.simplejavamail.email.internal.InternalEmailPopulatingBuilder;
import org.simplejavamail.internal.config.ConfigurationLocks;
import org.simplejavamail.internal.config.ConfigurationSnapshot;
import org.simplejavamail.internal.util.SmtpDiagnosticText;
import org.simplejavamail.internal.util.SmtpProbeReports;
import org.simplejavamail.mailer.MailValidationException;
import org.simplejavamail.mailer.internal.SmtpProbeRequest.Interruption;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** A short-lived view of one configured path. Only detached findings escape the inspection. */
final class DeliveryRoute {
    private static final String RETIRED = "A Mailer on this route is no longer available. Inspect the active configuration again.";
    private static final String INTERRUPTED = "Inspection was interrupted before checking this destination.";
    @Nullable final MailerImpl destination;
    private final List<MailerImpl> stages;
    @Nullable private final String host;
    @Nullable private final Integer port;
    @Nullable private final String captureFailure;

    private DeliveryRoute(@Nullable final MailerImpl destination, final List<MailerImpl> stages,
            @Nullable final String host, @Nullable final Integer port, @Nullable final String captureFailure) {
        this.destination = destination;
        this.stages = stages;
        this.host = host;
        this.port = port;
        this.captureFailure = captureFailure;
    }

    static DeliveryRoute direct(final MailerImpl mailer) {
        return new DeliveryRoute(mailer, List.of(mailer), null, null, null);
    }

    static List<MailRouteResult<SmtpDeliveryEnvelope>> preview(final MailerImpl initiator, final Email email) {
        try (Interruption interruption = new Interruption()) {
            return visit(capture(initiator, interruption), (route, stop) -> route.envelope(email, stop), interruption);
        }
    }

    static <T> List<MailRouteResult<T>> inspect(final MailerImpl initiator, final Inspection<T> inspection, final Interruption interruption) {
        return visit(capture(initiator, interruption), inspection, interruption);
    }

    private static <T> List<MailRouteResult<T>> visit(final List<DeliveryRoute> routes, final Inspection<T> inspection,
            final Interruption interruption) {
        final List<MailRouteResult<T>> results = new ArrayList<>();
        for (DeliveryRoute route : routes) {
            results.add(route.inspect(inspection, interruption));
            interruption.observe();
        }
        return List.copyOf(results);
    }

    private static List<DeliveryRoute> capture(final MailerImpl initiator, final Interruption interruption) {
        return MailSendOperations.whileReadingSessionSettings(() -> captureRoutes(initiator, interruption));
    }

    /** As in sending, a cluster reached again through another failover stage is visited only once. */
    private static List<DeliveryRoute> captureRoutes(final MailerImpl initiator, final Interruption interruption) {
        final List<DeliveryRoute> routes = new ArrayList<>();
        final List<MailerImpl> path = new ArrayList<>();
        final Set<UUID> seen = new HashSet<>();
        for (MailerImpl stage = initiator; stage != null; stage = stage.failoverMailer()) {
            path.add(stage);
            final List<MailerImpl> stages = List.copyOf(path);
            if (!stage.supportsPoolCapacity() || stage.operations().isClosing()) {
                final MailerImpl destination = stage;
                routes.add(snapshot(destination.connectionObserver(), stages, interruption, () -> destination));
            } else if (seen.add(stage.getOperationalConfig().getClusterKey())) {
                captureCluster(routes, stage, stages, interruption);
            }
        }
        return routes;
    }

    private static void captureCluster(final List<DeliveryRoute> routes, final MailerImpl stage, final List<MailerImpl> stages,
            final Interruption interruption) {
        final UUID cluster = stage.getOperationalConfig().getClusterKey();
        final Map<Session, PoolConnectionObserver> members;
        try {
            members = interruption.read(() -> stage.poolModule().poolMembers(cluster));
        } catch (IllegalStateException retired) {
            routes.add(unavailable(stages));
            return;
        }
        if (members.isEmpty()) {
            routes.add(unavailable(stages));
            return;
        }
        for (Map.Entry<Session, PoolConnectionObserver> member : members.entrySet()) {
            routes.add(snapshot(member.getValue(), stages, interruption, () -> MailerImpl.selectedOwnerOrNull(member.getKey())));
        }
    }

    /** Capture the endpoint before another route's network check. A caller may reuse the Session after close. */
    private static DeliveryRoute snapshot(final PoolConnectionObserver registration, final List<MailerImpl> stages,
            final Interruption interruption, final Supplier<MailerImpl> lookup) {
        if (!(registration instanceof DestinationConnectionObserver)) {
            return unavailable(stages);
        }
        final MailSendOperations operations = ((DestinationConnectionObserver) registration).operations();
        try (MailSendOperations.Scope scope = operations.tryOpenScope()) {
            if (scope == null) {
                return unavailable(stages);
            }
            // Even looking up the owner can invoke application code in a supplied Session's Properties.
            return operations.withinOperation(() -> {
                final MailerImpl owner = interruption.read(lookup);
                if (owner == null || owner.connectionObserver() != registration) {
                    return unavailable(stages);
                }
                return captureEndpoint(owner, stages, interruption);
            });
        } catch (RuntimeException unreadableConfiguration) {
            return new DeliveryRoute(null, stages, null, null,
                    "Could not read this Mailer's Session. Check its properties and relay settings.");
        }
    }

    private static DeliveryRoute captureEndpoint(final MailerImpl owner, final List<MailerImpl> stages,
            final Interruption interruption) {
        final Session session = owner.getSession();
        final String protocol = interruption.read(() -> session.getProperty("mail.transport.protocol"));
        if (protocol == null) {
            return new DeliveryRoute(owner, stages, null, null, null);
        }
        final String host = SmtpDiagnosticText.display(SmtpProbeReports.configuredHost(session, protocol, interruption::observe));
        final int port = SmtpProbeReports.configuredPort(session, protocol, interruption::observe);
        return new DeliveryRoute(owner, stages, host, port < 0 ? null : port, null);
    }

    private static DeliveryRoute unavailable(final List<MailerImpl> stages) {
        return new DeliveryRoute(null, stages, null, null, RETIRED);
    }

    private <T> MailRouteResult<T> inspect(final Inspection<T> inspection, final Interruption interruption) {
        final var result = Finding.<T>builder().stage(stages.size()).smtpHost(host).smtpPort(port)
                .configuredName(destination == null ? null : destination.definition().name);
        if (destination == null) {
            return result.failureDescription(captureFailure).build();
        }
        if (destination.operations().isClosing() || stages.stream().anyMatch(stage -> stage.operations().isClosing())) {
            return result.failureDescription(RETIRED).build();
        }
        try {
            if (interruption.observe()) {
                return result.failureDescription(INTERRUPTED).build();
            }
            return result.value(inspection.inspect(this, interruption)).build();
        } catch (RuntimeException failure) {
            return result.failureDescription(describeFailure(failure, interruption)).build();
        }
    }

    <T> T probe(final Interruption interruption, final Supplier<T> exchange, final BiFunction<T, Boolean, T> interrupted) {
        final T report = destination.withConnectionCheck("probing", stages, interruption, exchange);
        // The adapter cannot report an interruption first observed while returning this destination's scope.
        final boolean observedEarlier = interruption.wasObserved();
        return interruption.observe() ? interrupted.apply(report, !observedEarlier) : report;
    }

    /** Only report known facts. Exception text can contain configured secrets, addresses or message content. */
    static String describeFailure(final Exception failure, final Interruption interruption) {
        // Even a local refusal can be followed by application code during provider discovery.
        if (interruption.observe()) {
            return INTERRUPTED;
        }
        if (failure instanceof MailerImpl.ConnectionCheckClosed) {
            return RETIRED;
        }
        if (failure instanceof ConfigurationLocks.Conflict) {
            final String key = ((ConfigurationLocks.Conflict) failure).getLockedPropertyName();
            return "This route cannot meet the requirement set by " + key + ". Check the Email and this Mailer's settings.";
        }
        if (failure instanceof SessionBasedEmailToMimeMessageConverter.NonSmtpDestination) {
            return SessionBasedEmailToMimeMessageConverter.NonSmtpDestination.DESCRIPTION;
        }
        if (failure instanceof InternalEmailPopulatingBuilder.ConflictingProtection) {
            return "This route combines S/MIME and OpenPGP. Check the Email and the Mailer's required protection settings.";
        }
        if (failure instanceof MailValidationException || failure instanceof MessagingException || failure instanceof IllegalArgumentException) {
            return "Cannot resolve the Email's delivery instructions. Check the addresses and recipient notification settings.";
        }
        return "Could not inspect this route. Check the Mailer's Session and provider configuration.";
    }

    Email metadata(final Email original, final Interruption interruption) {
        return destination.deliveryMetadata(original, stages, interruption);
    }

    private SmtpDeliveryEnvelope envelope(final Email email, final Interruption interruption) {
        try {
            return destination.intendedEnvelope(metadata(email, interruption), interruption::read);
        } catch (MessagingException invalid) {
            throw new IllegalArgumentException("Could not resolve the delivery addresses.", invalid);
        }
    }

    Optional<String> lockedSenderProperty() {
        final var locks = ConfigurationSnapshot.locksOf(destination.definition().config);
        final Property sender = Property.DEFAULT_BOUNCETO_ADDRESS;
        if (locks.contains(sender)) {
            return Optional.of(locks.fullLockedPropertyName(sender));
        }
        return stages.stream().map(stage -> ConfigurationSnapshot.locksOf(stage.definition().config))
                .filter(owner -> owner.contains(sender)).map(owner -> owner.fullLockedPropertyName(sender)).findFirst();
    }

    @FunctionalInterface
    interface Inspection<T> {
        T inspect(DeliveryRoute route, Interruption interruption);
    }

    @Getter
    @Builder
    private static final class Finding<T> implements MailRouteResult<T> {
        private static final long serialVersionUID = 1L;
        private final int stage;
        @Nullable private final String configuredName;
        @Nullable private final String smtpHost;
        @Nullable private final Integer smtpPort;
        @Nullable private final String failureDescription;
        @Nullable private final T value;

        @Override
        public Optional<T> getResult() {
            return Optional.ofNullable(value);
        }
    }
}
