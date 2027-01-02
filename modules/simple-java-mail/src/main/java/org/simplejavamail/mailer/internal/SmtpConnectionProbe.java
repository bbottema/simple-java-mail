package org.simplejavamail.mailer.internal;

import jakarta.mail.Authenticator;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport.RecipientResult;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;
import org.simplejavamail.internal.util.MailProviderDiscovery;
import org.simplejavamail.internal.util.ProbeSessionSetup;
import org.simplejavamail.internal.util.SmtpProbeReports;
import org.simplejavamail.mailer.internal.SmtpProbeRequest.Interruption;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Properties;
import java.util.ServiceConfigurationError;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Selects inspection support and isolates credentials/configuration for a dedicated connection probe. */
final class SmtpConnectionProbe {
    private SmtpConnectionProbe() {
    }

    @NotNull
    static SmtpConnectionReport probe(@NotNull final Session source, @NotNull final OperationalConfig config,
            final boolean authenticate, final Interruption interruption) {
        return withProvider(source, config, authenticate, false, interruption, (adapter, provider, started) -> {
            final var connector = prepareConnector(source, provider, config, authenticate, false, interruption);
            final SmtpConnectionReport report;
            try {
                report = adapter.probe(connector.session, authenticate, connector);
            } finally {
                interruption.observe();
            }
            if (report.isInterrupted()) {
                interruption.record();
            }
            return connector.finishConnection(report, started);
        }, Function.identity());
    }

    static SmtpRecipientProbeReport recipients(final Session source, final OperationalConfig config, final boolean authenticate,
            final SmtpDeliveryEnvelope envelope, @Nullable final String from, final Interruption interruption) {
        // Draft validation and sender lookup may already have stopped the recipient check.
        final boolean stoppedBeforeSetup = interruption.wasObserved();
        return withProvider(source, config, authenticate, true, interruption, (adapter, provider, started) -> {
            final var connector = prepareConnector(source, provider, config, authenticate, true, interruption);
            try {
                final var report = adapter.probeRecipients(connector.session, authenticate, connector, envelope, from,
                        config.isLegacySmtpContentSupportEnabled());
                interruption.observe();
                if (report.isInterrupted()) {
                    interruption.record();
                }
                final var connection = connector.finishConnection(report.getConnectionReport(), started);
                return verifyRecipients(report, connector.setupReport(connection), envelope);
            } catch (ProbeSessionSetup.Failure beforeConnect) {
                // withProvider can still establish that every recipient is unattempted.
                throw beforeConnect;
            } catch (RuntimeException | ServiceConfigurationError missingReport) {
                interruption.observe();
                // Once the adapter takes over, only its report can establish which commands reached the relay.
                final var unknown = SmtpProbeReports.begin(source, authenticate, interruption::observe).startedAt(started).completedAt(Instant.now())
                        .supported(true).failureDescription("The provider did not return a usable probe report. "
                                + "Check the probe adapter before relying on any recipient results.").build();
                return withoutReplies(connector.setupReport(unknown), envelope, true);
            }
        }, failure -> {
            final boolean interruptedDuringSetup = !stoppedBeforeSetup && interruption.wasObserved();
            return unattempted(interruptedDuringSetup ? interrupted(failure, false) : failure, envelope);
        });
    }

    /** Keep earlier failures and all observed replies. A caller interruption does not identify a failed SMTP command. */
    static SmtpConnectionReport interrupted(final SmtpConnectionReport report, final boolean firstSeenOnReturn) {
        final var stopped = report.toBuilder().interrupted(true);
        if (report.getFailurePhase() != null || firstSeenOnReturn && report.getFailureDescription() != null) {
            final String note = "The connection check was also interrupted.";
            if (!report.getWarnings().contains(note)) {
                final List<String> warnings = new ArrayList<>(report.getWarnings());
                warnings.add(note);
                stopped.warnings(warnings);
            }
        } else if (report.getFailureDescription() == null) {
            stopped.failureDescription("The connection check was interrupted.");
        }
        return stopped.build();
    }

    static SmtpRecipientProbeReport interrupted(final SmtpRecipientProbeReport report, final boolean firstSeenOnReturn) {
        final var stopped = report.toBuilder().interrupted(true);
        final String problem = report.getFailureDescription();
        if (problem == null) {
            stopped.failureDescription("The recipient check was interrupted.");
        } else if (firstSeenOnReturn) {
            // The description may come from the connection subreport. Leave that earlier result intact.
            stopped.failureDescription(problem + " The check was also interrupted.");
        }
        return stopped.build();
    }

    /** A provider can return a shorter list even when every reply it did report was positive. */
    private static SmtpRecipientProbeReport verifyRecipients(final SmtpRecipientProbeReport report,
            final SmtpConnectionReport connection, final SmtpDeliveryEnvelope envelope) {
        final var checked = report.toBuilder().connectionReport(connection);
        if (report.getSenderResponse().isPresent() && !confirmsSender(report, envelope)) {
            checked.failureDescription("The provider did not confirm the requested envelope sender. Check the probe adapter's sender settings.");
        }
        final var expected = envelope.getRecipients();
        final var answers = report.getRecipientResults();
        final int matched = matchingPrefix(expected, answers);
        if (matched == expected.size() && matched == answers.size()) {
            return checked.build();
        }

        return checked.recipientResults(reliableAnswers(expected, answers, matched))
                .failureDescription("The provider returned a different recipient list. Check the probe adapter's handling of order and repeated addresses.")
                .build();
    }

    private static int matchingPrefix(final List<Recipient> expected, final List<RecipientResult> answers) {
        int matched = 0;
        while (matched < expected.size() && matched < answers.size()
                && expected.get(matched).getAddress().equals(answers.get(matched).getEnvelopeAddress())) {
            matched++;
        }
        return matched;
    }

    private static List<RecipientResult> reliableAnswers(final List<Recipient> expected, final List<RecipientResult> answers,
            final int matched) {
        // A missing or extra occurrence can make even an apparently matching reply ambiguous.
        final int reliableCount = Math.min(unambiguousPrefix(expected, matched, Recipient::getAddress),
                unambiguousPrefix(answers, matched, RecipientResult::getEnvelopeAddress));
        final List<RecipientResult> reliable = new ArrayList<>(answers.subList(0, reliableCount));
        // UNKNOWN leaves issuance open. NOT_ATTEMPTED would claim knowledge the adapter did not give us.
        for (int index = reliableCount; index < expected.size(); index++) {
            reliable.add(new RecipientResult(expected.get(index).getAddress(), true, null));
        }
        return reliable;
    }

    /**
     * Match the common prefix again from the end, preserving order. For A,B,B versus A,B the reply
     * for B could be either occurrence. In A,B,A versus A,B the intervening B fixes the first A.
     * Stop as soon as the remaining prefix has only its original positions available.
     */
    private static <T> int unambiguousPrefix(final List<T> entries, final int matched, final Function<T, String> mailbox) {
        int reliable = matched;
        for (int index = entries.size() - 1; reliable > 0 && index >= reliable; index--) {
            if (mailbox.apply(entries.get(index)).equals(mailbox.apply(entries.get(reliable - 1)))) {
                reliable--;
            }
        }
        return reliable;
    }

    private static boolean confirmsSender(final SmtpRecipientProbeReport report, final SmtpDeliveryEnvelope envelope) {
        final String actual = report.getEnvelopeSender();
        return actual != null && !actual.isBlank() && (envelope.getSender() == null || envelope.getSender().equals(actual));
    }

    /** Resolve support once, even when the draft failed locally and no dedicated Session is needed. */
    private static <T> T withProvider(final Session source, final OperationalConfig config, final boolean authenticate,
            final boolean inspectRecipients, final Interruption interruption, final Inspection<T> inspection,
            final Function<SmtpConnectionReport, T> incomplete) {
        final boolean stoppedBeforeDiscovery = interruption.wasObserved();
        final Instant started = Instant.now();
        final var initial = SmtpProbeReports.begin(source, authenticate, interruption::observe).startedAt(started);
        if (config.getCustomMailer() != null) {
            return incomplete.apply(unavailable(initial, "CustomMailer owns its connection. Use its diagnostics or testConnection()."));
        }
        final String protocol = interruption.read(() -> source.getProperty("mail.transport.protocol"));
        if (protocol == null) {
            return incomplete.apply(unavailable(initial, "Declare mail.transport.protocol on the supplied Session or through withProperty(...) before probing. "
                    + "Simple Java Mail cannot inspect the Session's private address mapping to choose the correct protocol and endpoint."));
        }
        try {
            final Provider provider = source.getProvider(protocol);
            interruption.observe();
            // A class selector can resolve a provider registered for a different protocol and endpoint.
            if (interruption.read(provider::getType) != Provider.Type.TRANSPORT
                    || !protocol.equals(interruption.read(provider::getProtocol))) {
                return incomplete.apply(unavailable(initial, "The Session needs a transport provider registered for the protocol "
                        + "named by mail.transport.protocol. Check the provider class selected for that protocol."));
            }
            final SmtpConnectionProbeAdapter adapter = selectAdapter(provider, interruption);
            if (adapter == null) {
                return incomplete.apply(unavailable(initial, "No SMTP connection-probe adapter supports provider '" + provider.getClassName()
                        + "'. Keep using testConnection() or supply an adapter for that provider."));
            }
            if (!config.getServerPublicKeyPins().isEmpty() && !interruption.read(adapter::supportsServerPublicKeyPinning)) {
                return incomplete.apply(unavailable(initial, "This probe adapter cannot check server public key pins. "
                        + "Use a probe adapter with pinning support before checking this relay."));
            }
            if (inspectRecipients && !interruption.read(adapter::supportsRecipientProbe)) {
                return incomplete.apply(unavailable(initial, "The selected provider can check a connection but cannot inspect SMTP recipients. "
                        + "Use a provider with recipient probe support."));
            }
            initial.supported(true);
            // Discovery is also needed to describe local failures. Only a live inspection can enter the adapter.
            if (interruption.observe()) {
                final String reason = stoppedBeforeDiscovery
                        ? "The check was interrupted before connection setup."
                        : "The connection check was interrupted.";
                return incomplete.apply(initial.completedAt(Instant.now()).failureDescription(reason).build());
            }
            return inspection.run(adapter, provider, started);
        } catch (MessagingException | RuntimeException | ServiceConfigurationError failure) {
            interruption.observe();
            return incomplete.apply(initial.completedAt(Instant.now()).failurePhase(SmtpConnectionPhase.SETUP)
                    .failureDescription(SmtpProbeReports.describeFailure(SmtpConnectionPhase.SETUP, failure)).build());
        }
    }

    @FunctionalInterface
    private interface Inspection<T> {
        T run(SmtpConnectionProbeAdapter adapter, Provider provider, Instant started) throws MessagingException;
    }

    static SmtpRecipientProbeReport failed(final Session source, final OperationalConfig config, final boolean authenticate,
            @Nullable final SmtpDeliveryEnvelope envelope, final String description, final Interruption interruption) {
        final var connection = withProvider(source, config, authenticate, true, interruption, (adapter, provider, started) ->
                SmtpProbeReports.begin(source, authenticate, interruption::observe).supported(true).startedAt(started).completedAt(Instant.now())
                        .failurePhase(SmtpConnectionPhase.SETUP).failureDescription(description).build(), Function.identity());
        // Keep the draft error visible even when the connection report also explains an unsupported provider.
        return unattempted(connection, envelope).toBuilder().failureDescription(description).build();
    }

    private static SmtpRecipientProbeReport unattempted(final SmtpConnectionReport setup, @Nullable final SmtpDeliveryEnvelope envelope) {
        return withoutReplies(setup, envelope, false);
    }

    private static SmtpRecipientProbeReport withoutReplies(final SmtpConnectionReport connection,
            @Nullable final SmtpDeliveryEnvelope envelope, final boolean possiblyAttempted) {
        return SmtpRecipientProbeReport.builder().connectionReport(connection)
                .recipientResults(envelope == null ? List.of() : envelope.getRecipients().stream()
                        .map(r -> new RecipientResult(r.getAddress(), possiblyAttempted, null))
                        .collect(Collectors.toList())).build();
    }

    /** A recipient check can be interrupted after the connection already completed or failed. */
    private static final class ProbeConnector implements SmtpConnectionProbeAdapter.Connector, ProbeSessionSetup {
        private final ProbeSessionSettings expected;
        private final Session session;
        private final boolean authenticate;
        private final Interruption interruption;
        private boolean decorated;
        private boolean setupFinished;
        private boolean interruptedDuringSetup;

        private ProbeConnector(final Session session, final boolean authenticate, final Interruption interruption,
                final ProbeSessionSettings expected) {
            this.expected = expected;
            this.session = session;
            this.authenticate = authenticate;
            this.interruption = interruption;
        }

        @Override public void replacing(String property, @Nullable Object original, Object replacement) {
            expected.replacing(property, original, replacement);
            decorated = true;
        }

        @Override public void verifySetup() {
            expected.verify(session);
            checkInterrupted(interruption);
        }

        @Override
        public void connect(final Transport transport) throws MessagingException {
            boolean connected = false;
            try {
                SmtpConnectionProbe.connect(transport, session, authenticate, interruption);
                connected = true;
            } finally {
                // A successful final login reply still counts, even if the caller stops before MAIL FROM.
                interruptedDuringSetup = interruption.observe() && !connected;
                setupFinished = true;
            }
        }

        @Override
        public void reportInterruption() {
            interruption.record();
            if (!setupFinished) {
                // The provider may be interrupted while constructing the transport, before connect().
                interruptedDuringSetup = true;
            }
        }

        private SmtpConnectionReport finishConnection(final SmtpConnectionReport report, final Instant started) {
            final var checked = report.toBuilder().startedAt(started).completedAt(Instant.now()).authenticationRequested(authenticate);
            if (decorated && !setupFinished) {
                // A managed adapter can read the endpoint from a rejected copy. Other adapters own their reports.
                expected.reportEndpoint(checked);
            }
            if (report.getFailurePhase() == null && report.isSupported() && report.isConnected()
                    && authenticate && !report.isAuthenticated()) {
                checked.failurePhase(SmtpConnectionPhase.AUTHENTICATION)
                        .failureDescription("The provider did not confirm the requested login. Check the credentials and the probe adapter.");
            }
            return checked.build();
        }

        private SmtpConnectionReport setupReport(final SmtpConnectionReport report) {
            return interruptedDuringSetup ? interrupted(report, false) : report;
        }
    }

    /** Provider lookup and the caller's credential supplier can each block after lifecycle admission. */
    private static void connect(final Transport transport, final Session session, final boolean authenticate,
            final Interruption interruption) throws MessagingException {
        checkInterrupted(interruption);
        final var token = authenticate
                ? OAuth2AccessTokenResolver.captureAccessTokenProvider(session, () -> checkInterrupted(interruption)) : null;
        checkInterrupted(interruption);
        if (token == null) {
            transport.connect();
            return;
        }
        final String accessToken;
        try {
            accessToken = token.get();
        } catch (RuntimeException failure) {
            throw credentialFailure(failure, interruption);
        }
        checkInterrupted(interruption);
        transport.connect(null, accessToken);
    }

    /** A blocking supplier can clear the flag when it throws. A failed worker's interruption belongs to that worker. */
    private static RuntimeException credentialFailure(final RuntimeException failure, final Interruption interruption) {
        interruption.observe();
        final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ExecutionException || cause instanceof CompletionException) {
                return failure;
            }
            if (cause instanceof InterruptedException) {
                interruption.record();
                Thread.currentThread().interrupt();
                final var stopped = new CancellationException("The credential request was interrupted.");
                stopped.initCause(failure);
                return stopped;
            }
        }
        return failure;
    }

    private static void checkInterrupted(final Interruption interruption) {
        if (interruption.observe()) {
            throw new CancellationException("The connection check was interrupted.");
        }
    }

    @Nullable
    private static SmtpConnectionProbeAdapter selectAdapter(final Provider provider, final Interruption interruption) {
        SmtpConnectionProbeAdapter selected = null;
        for (final SmtpConnectionProbeAdapter candidate : MailProviderDiscovery.newProviders(SmtpConnectionProbeAdapter.class)) {
            if (interruption.read(() -> candidate.supportsProvider(provider))) {
                if (selected != null) {
                    throw new IllegalStateException("More than one SMTP connection-probe adapter matches the selected provider.");
                }
                selected = candidate;
            }
        }
        return selected;
    }

    private static SmtpConnectionReport unavailable(final SmtpConnectionReport.SmtpConnectionReportBuilder initial, final String reason) {
        return initial.supported(false).completedAt(Instant.now()).failurePhase(SmtpConnectionPhase.SETUP).failureDescription(reason).build();
    }

    private static ProbeConnector prepareConnector(final Session source, final Provider provider, final OperationalConfig config,
            final boolean authenticate, final boolean inspectRecipients, final Interruption interruption) throws MessagingException {
        final var expected = new ProbeSessionSettings(source, provider, !config.getServerPublicKeyPins().isEmpty(), interruption);
        checkInterrupted(interruption);
        final Properties original = source.getProperties();
        final Properties properties = interruption.read(() -> (Properties) original.clone());
        if (properties == original) { throw new IllegalArgumentException("The probe needs an independent settings copy."); }
        checkInterrupted(interruption);
        // A clone retains the caller's Properties subclass. Each write can run application code.
        final BiConsumer<String, String> configure = (key, value) -> {
            properties.setProperty(key, value);
            checkInterrupted(interruption);
        };
        final String protocol = interruption.read(provider::getProtocol);
        checkInterrupted(interruption);
        configure.accept("mail.transport.protocol", protocol);
        configure.accept("mail." + protocol + ".auth", Boolean.toString(authenticate));
        // Only a connection-only check can ignore the configured address encoding.
        if (!inspectRecipients) {
            configure.accept("mail.mime.allowutf8", "false");
        }
        configure.accept("mail.debug", "false");
        configure.accept("mail.debug.auth", "false");
        configure.accept("mail.debug.auth.username", "false");
        configure.accept("mail.debug.auth.password", "false");
        final Session session = Session.getInstance(properties, authenticate ? new ProbeAuthenticator(source, properties, protocol, interruption) : null);
        checkInterrupted(interruption);
        session.addProvider(provider);
        checkInterrupted(interruption);
        session.setProvider(provider);
        checkInterrupted(interruption);
        final var connector = new ProbeConnector(session, authenticate, interruption, expected);
        connector.verifySetup();
        return connector;
    }

    /** Forward authentication lazily, including an existing Session cache, without copying that cache into the no-auth path. */
    private static final class ProbeAuthenticator extends Authenticator {
        private final Session source;
        private final Properties properties;
        private final String protocol;
        private final Interruption interruption;

        private ProbeAuthenticator(final Session source, final Properties properties, final String protocol, final Interruption interruption) {
            this.source = source;
            this.properties = properties;
            this.protocol = protocol;
            this.interruption = interruption;
        }

        @Override
        protected PasswordAuthentication getPasswordAuthentication() {
            checkInterrupted(interruption);
            final String fallback = interruption.read(() -> properties.getProperty("mail.host", "localhost"));
            final String host = interruption.read(() -> properties.getProperty("mail." + protocol + ".host", fallback));
            checkInterrupted(interruption);
            final URLName key = new URLName(protocol, host, getRequestingPort(), null, getDefaultUserName(), null);
            final PasswordAuthentication cached = source.getPasswordAuthentication(key);
            checkInterrupted(interruption);
            if (cached != null) {
                return cached;
            }
            try {
                final var password = source.requestPasswordAuthentication(getRequestingSite(), getRequestingPort(),
                        getRequestingProtocol(), getRequestingPrompt(), getDefaultUserName());
                checkInterrupted(interruption);
                return password;
            } catch (RuntimeException failure) {
                throw credentialFailure(failure, interruption);
            }
        }
    }

}
