package org.simplejavamail.thirdpartyprobe;

import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Authenticator;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;
import org.simplejavamail.config.ConfigLoader;

import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * This little program proves an application-supplied probe adapter actually loads and works when Angus is absent.
 * Maven verify packages it separately and runs the same fixture on the classpath and module path. Only the synthetic
 * provider is exercised: no sockets, messages, internal SJM helper classes or test-framework dependencies are involved.
 */
public final class ThirdPartyProbeConsumer {
    public static void main(final String[] args) throws Exception {
        check(ThirdPartyProbeConsumer.class.getModule().isNamed() == "jpms".equals(args[0]), "Wrong runtime path for the fixture");
        assertAngusIsAbsent();
        check(!new PartialProbeAdapter().supportsServerPublicKeyPinning(), "A legacy probe must not promise pinning");
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        ConnectionFailoverConsumer.verify(mail, mail.emailBuilder().startingBlank().from("sender@example.org")
                .withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("recipient@example.org").withType(RecipientType.TO).build())
                .withPlainText("Must not reach MIME conversion").buildEmail());
        check(ServiceLoader.load(SmtpConnectionProbeAdapter.class).stream()
                .filter(provider -> provider.type() == PartialProbeAdapter.class).count() == 1, "The fixture adapter was not discovered");
        final SmtpConnectionProbeAdapter.Connector existing = transport -> transport.connect();
        existing.reportInterruption();
        check(!Thread.currentThread().isInterrupted(), "The default callback must leave a lambda connector unchanged");
        verifyInterruptedCleanup(mail, false);
        verifyInterruptedCleanup(mail, true);
        verifyReportedInterruption(mail);
        verifyProviderCopy(mail);
        verifyProviderDefaultPort();
        for (final boolean async : new boolean[]{false, true}) {
            verifyLocalFailureSupport(mail, async);
            verifyRecipientEvidence(mail, async);
            verifyRepeatedMailboxes(mail, async);
            verifyLegacyPermission(mail, async);
            verifyPartialReportsAndIsolation(async);
            verifyFailuresAndRecovery(async);
            verifyUnsupportedProviderDoesNotConnect(async);
        }
        check((PartialProbeAdapter.FACTORY_CALLS.get() > 0) == "jpms".equals(args[0]),
                "Discovery must preserve JPMS provider methods and classpath constructors");
        System.out.println("Third-party SMTP probe fixture passed (" + args[0] + ")");
    }

    /** The adapter knows its own default port even when it declines to open a transport. */
    private static void verifyProviderDefaultPort() throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.getProperties().remove("mail.smtp.port");
        try (Mailer sender = mailer(source, new AtomicInteger())) {
            final int transports = FixtureTransport.CREATED.size();
            final SmtpConnectionReport report = sender.sync().probe().connection();
            check(!report.isSupported() && report.getFailurePhase() == SmtpConnectionPhase.SETUP, "Lost the adapter's refusal");
            check(Integer.valueOf(2465).equals(report.getPort()), "Replaced the provider's default port");
            check(FixtureTransport.CREATED.size() == transports, "A declined probe opened a transport");
        }
    }

    /** A custom settings copy can replace the selected transport after Jakarta Mail installs the provider. */
    private static void verifyProviderCopy(final SimpleJavaMail mail) throws Exception {
        final var properties = new Properties() {
            boolean changeProvider;
            private boolean isolated;

            @Override public Object setProperty(String key, String value) {
                if (changeProvider && "mail.debug.auth.password".equals(key)) { isolated = true; }
                return super.setProperty(key, value);
            }

            @Override public Object put(final Object key, final Object value) {
                if (isolated && "mail.smtp.class".equals(key)) {
                    // Simulate a custom property store rewriting the transport selector during setProvider.
                    return super.put(key, "fixture.AlternateTransport");
                }
                return super.put(key, value);
            }
        };
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty("mail.smtp.port", "2525");
        properties.setProperty("fixture.replies", "all");
        final Session session = Session.getInstance(properties);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1"));
        try (Mailer sender = mailer(session, new AtomicInteger())) {
            int transports = FixtureTransport.CREATED.size();
            properties.changeProvider = true;
            check(sender.sync().probe().connection().getFailurePhase() == SmtpConnectionPhase.SETUP, "Copy changed provider");
            var inspection = sender.sync().probe().withEnvelopeSender("sender@example.org");
            var result = inspection.recipients(List.of(mail.recipientBuilder().to("buyer@example.org")));
            check(result.getConnectionReport().getFailurePhase() == SmtpConnectionPhase.SETUP, "Copy changed provider");
            check(result.getRecipientResults().get(0).getRcptStatus() == SmtpRecipientStatus.NOT_ATTEMPTED, "Unexpected command");
            check(FixtureTransport.CREATED.size() == transports, "Provider changed before transport construction");
            properties.changeProvider = false;
            check(sender.sync().probe().connection().isSuccessful(), "A valid copy must still work");
        }
    }

    /** Exercise both an unmodified adapter leaving the flag set and one reporting it before returning with a clear flag. */
    private static void verifyInterruptedCleanup(final SimpleJavaMail mail, final boolean consume) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1"));
        source.getProperties().setProperty("fixture.replies", "all");
        source.getProperties().setProperty("fixture.interrupt.close", "true");
        source.getProperties().setProperty("fixture.consume.interruption", Boolean.toString(consume));
        try (Mailer mailer = mailer(source, new AtomicInteger())) {
            final var probe = mailer.sync().probe().withEnvelopeSender("sender@example.org").allRoutes();
            final var sample = List.of(mail.recipientBuilder().to("buyer@example.org"));
            try {
                final var report = probe.recipients(sample);
                final var result = report.getRoutes().get(0).getResult().orElseThrow();
                check(Thread.currentThread().isInterrupted() && report.isInterrupted(), "The caller lost its interrupt");
                check(result.isInterrupted() && !result.getConnectionReport().isInterrupted(), "Cleanup changed the completed setup");
                check(result.areAllRecipientsAccepted() && result.getResetResponse().isPresent(), "Lost the relay's replies");
                check(!report.isSuccessful() && !result.isSuccessful() && result.getFailureDescription().contains("interrupted"),
                        "A normal provider return hid the interruption");
            } finally {
                Thread.interrupted();
            }
            try {
                final var report = probe.connection();
                final var result = report.getRoutes().get(0).getResult().orElseThrow();
                check(Thread.currentThread().isInterrupted() && report.isInterrupted(), "The connection probe lost its interrupt");
                check(result.isInterrupted() && result.isConnected() && !result.isSuccessful(), "The completed connection was lost");
            } finally {
                Thread.interrupted();
            }
            source.getProperties().remove("fixture.interrupt.close");
            check(probe.connection().isSuccessful() && probe.recipients(sample).isSuccessful(),
                    "Interruption must not leak into reuse of the same request or Session");
        }
    }

    /** A provider may return its only record of an interruption after cleanup cleared the thread flag. */
    private static void verifyReportedInterruption(final SimpleJavaMail mail) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        final Session other = sourceSession(new AtomicInteger());
        final var provider = new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1");
        source.setProvider(provider);
        other.setProvider(provider);
        other.getProperties().setProperty("fixture.replies", "all");
        final var sample = List.of(mail.recipientBuilder().to("buyer@example.org"));
        try (Mailer next = mail.mailerBuilder(other).buildMailer();
             Mailer first = mail.mailerBuilder(source).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            final var probe = first.sync().probe().withEnvelopeSender("sender@example.org").allRoutes();
            for (String mode : List.of("interrupted-connection", "interrupted-recipient")) {
                source.getProperties().setProperty("fixture.replies", mode);
                try {
                    final var report = probe.recipients(sample);
                    final var result = report.getRoutes().get(0).getResult().orElseThrow();
                    check(Thread.currentThread().isInterrupted() && report.isInterrupted(), "Lost the provider's interruption");
                    check(result.isInterrupted() && !result.isSuccessful(), "A stopped recipient check succeeded");
                    check(result.getConnectionReport().isInterrupted() == mode.equals("interrupted-connection"), "Wrong nested scope");
                    check(report.getRoutes().get(1).getResult().isEmpty(), "Called the next provider after interruption");
                } finally {
                    Thread.interrupted();
                }
            }
            source.getProperties().setProperty("fixture.replies", "interrupted-connection");
            try {
                final var report = probe.connection();
                check(Thread.currentThread().isInterrupted() && report.isInterrupted(), "Lost the interrupted connection");
                check(report.getRoutes().get(1).getResult().isEmpty(), "Continued to another relay after a stopped connection");
            } finally {
                Thread.interrupted();
            }
            source.getProperties().setProperty("fixture.replies", "all");
            check(probe.recipients(sample).isSuccessful(), "The next check inherited an old interruption");
        }
    }

    private static void verifyLegacyPermission(final SimpleJavaMail mail, final boolean async) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1"));
        source.getProperties().setProperty("fixture.replies", "legacy");
        final var sample = List.of(mail.recipientBuilder().to("buyer@example.org"));
        try (Mailer mailer = mail.mailerBuilder(source)
                .withConnectionConfig(ConnectionConfig.builder().withLegacySmtpContentSupport(true).build()).buildMailer()) {
            final var report = async ? mailer.async().probe().withEnvelopeSender("sender@example.org").recipients(sample).get(5, SECONDS)
                    : mailer.sync().probe().withEnvelopeSender("sender@example.org").recipients(sample);
            check(report.isSuccessful(), "The adapter must receive the configured legacy permission");
        }
    }

    private static void verifyRecipientEvidence(final SimpleJavaMail mail, final boolean async) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1"));
        final var buyer = mail.recipientBuilder().to("buyer@example.org");
        final var warehouse = mail.recipientBuilder().to("warehouse@example.org");
        final var sample = List.of(buyer, warehouse, buyer);
        try (Mailer mailer = mailer(source, new AtomicInteger())) {
            for (String mode : List.of("all", "short", "swapped", "extra", "forgot-login", "other-sender", "missing-sender", "lost-report")) {
                source.getProperties().setProperty("fixture.replies", mode);
                final var report = async ? mailer.async().probe().withAuthentication().withEnvelopeSender("sender@example.org")
                        .recipients(sample).get(5, SECONDS) : mailer.sync().probe().withAuthentication()
                        .withEnvelopeSender("sender@example.org").recipients(sample);
                check(report.isSuccessful() == mode.equals("all"), mode + " recipient report has wrong success status: " + report);
                check(report.getRecipientResults().size() == 3, "Missing or unexpected occurrences");
                for (int i = 0; i < sample.size(); i++) {
                    check(sample.get(i).getAddress().equals(report.getRecipientResults().get(i).getEnvelopeAddress()), "Wrong address order");
                }
                if (mode.equals("all")) {
                    check("250 2.1.0".equals(report.getSenderResponse().orElseThrow().getResponse()), "Sender kept raw text");
                    check("250 2.1.0".equals(report.getResetResponse().orElseThrow().getResponse()), "Reset kept raw text");
                    for (var entry : report.getRecipientResults()) {
                        check("250 2.1.0".equals(entry.getRcptResponse().orElseThrow().getResponse()), "Recipient kept raw text");
                    }
                }
                if (mode.endsWith("-sender")) {
                    check(report.getFailureDescription().contains("sender"), "Unconfirmed sender needs an explanation");
                    check(report.areAllRecipientsAccepted(), "Keep the answers for the exchange that actually took place");
                }
                if (mode.equals("lost-report")) {
                    check(report.getRecipientResults().stream().allMatch(r ->
                            r.getRcptStatus() == org.simplejavamail.api.mailer.SmtpRecipientStatus.UNKNOWN),
                            "Missing adapter evidence cannot prove that no commands were issued");
                }
                if (mode.equals("short")) {
                    check(!report.isComplete() && !report.areAllRecipientsAccepted(), "Invented a complete report");
                    check(report.getRecipientResults().subList(0, 2).stream().allMatch(reply -> reply.getRcptResponse().isPresent()),
                            "The warehouse reply identifies the buyer before it");
                    check(report.getRecipientResults().get(2).getRcptStatus() == SmtpRecipientStatus.UNKNOWN,
                            "An omitted occurrence has no known result");
                }
                if (mode.equals("swapped")) {
                    check(!report.isComplete() && report.getRecipientResults().stream().noneMatch(r -> r.getRcptResponse().isPresent()),
                            "A positional mismatch assigned replies to the wrong occurrences");
                }
                if (mode.equals("forgot-login")) {
                    check(!report.getConnectionReport().isSuccessful(), "Missing login was overlooked");
                    check(!probe(mailer, async, true).isSuccessful(), "Connection probe overlooked missing login");
                }
            }
            source.getProperties().setProperty("fixture.replies", "inferred");
            final var inferred = async ? mailer.async().probe().recipients(sample).get(5, SECONDS)
                    : mailer.sync().probe().recipients(sample);
            check(inferred.isSuccessful() && "provider@example.org".equals(inferred.getEnvelopeSender()),
                    "The provider may infer an unspecified sender");
        }
    }

    private static void verifyLocalFailureSupport(final SimpleJavaMail mail, final boolean async) throws Exception {
        final var sample = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org")
                .withHeader("Newsgroups", "news.example").buildEmail();
        for (String provider : List.of("unclaimed", "connection-only", "recipient-fixture")) {
            final AtomicInteger authenticationCalls = new AtomicInteger();
            final Session source = sourceSession(authenticationCalls);
            final String transport = provider.equals("unclaimed") ? "example.UnclaimedTransport" : FixtureTransport.class.getName();
            source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", transport, provider, "1"));
            try (Mailer mailer = mailer(source, new AtomicInteger())) {
                final int previousTransports = FixtureTransport.CREATED.size();
                final int previousChecks = PartialProbeAdapter.SUPPORT_CHECKS.get();
                final var report = async ? mailer.async().probe().withAuthentication().recipients(sample).get(5, SECONDS)
                        : mailer.sync().probe().withAuthentication().recipients(sample);
                check(report.getConnectionReport().isSupported() == provider.equals("recipient-fixture"),
                        "A local draft error changed recipient probe support for " + provider);
                check(!report.isSuccessful() && report.getFailureDescription().contains("Newsgroups"), "Lost the local preparation error");
                check(PartialProbeAdapter.SUPPORT_CHECKS.get() == previousChecks + 1, "Resolve provider support once per check");
                if (!report.getConnectionReport().isSupported()) {
                    check(report.getConnectionReport().getFailureDescription().contains("provider"), "Lost the provider limitation");
                }
                check(authenticationCalls.get() == 0 && FixtureTransport.CREATED.size() == previousTransports,
                        "Resolving a local failure must not authenticate or create a transport");
            }
        }
    }

    private static void verifyRepeatedMailboxes(final SimpleJavaMail mail, final boolean async) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "recipient-fixture", "1"));
        final var sample = List.of(mail.recipientBuilder().to("warehouse@example.org"),
                mail.recipientBuilder().withDeliveryStatusNotificationNotifyOptions(NotifyOption.FAILURE).to("buyer@example.org"),
                mail.recipientBuilder().withDeliveryStatusNotificationNotifyOptions(NotifyOption.NEVER).to("buyer@example.org"));
        try (Mailer mailer = mailer(source, new AtomicInteger())) {
            for (String mode : List.of("omitted-buyer", "extra-buyer")) {
                source.getProperties().setProperty("fixture.replies", mode);
                final int previousChecks = PartialProbeAdapter.SUPPORT_CHECKS.get();
                final var report = async ? mailer.async().probe().withEnvelopeSender("sender@example.org").recipients(sample).get(5, SECONDS)
                        : mailer.sync().probe().withEnvelopeSender("sender@example.org").recipients(sample);
                check(PartialProbeAdapter.SUPPORT_CHECKS.get() == previousChecks + 1, "The probe repeated provider selection");
                final var replies = report.getRecipientResults();
                check(!report.isSuccessful() && !report.isComplete() && replies.size() == 3, mode + " must leave the check incomplete");
                check(replies.get(0).getRcptStatus() == SmtpRecipientStatus.ACCEPTED, "Lost the warehouse reply");
                check(replies.subList(1, 3).stream().allMatch(reply -> reply.getRcptStatus() == SmtpRecipientStatus.UNKNOWN
                        && reply.getRcptResponse().isEmpty()), mode + " assigned a refusal to an ambiguous occurrence");
            }
        }
    }

    private static void verifyPartialReportsAndIsolation(final boolean async) throws Exception {
        final AtomicInteger authenticationCalls = new AtomicInteger();
        final AtomicInteger observerCalls = new AtomicInteger();
        final Session source = sourceSession(authenticationCalls);
        try (Mailer mailer = mailer(source, observerCalls)) {
            for (final boolean capabilitiesAvailable : new boolean[]{false, true}) {
                source.getProperties().setProperty("fixture.capabilities", Boolean.toString(capabilitiesAvailable));
                for (final boolean authenticate : new boolean[]{false, true, false}) {
                    final int previousAuthenticationCalls = authenticationCalls.get();
                    final SmtpConnectionReport report = probeAndCheckIsolation(mailer, source, async, authenticate);
                    check(report.isSupported() && report.isSuccessful() && report.isConnected(), "Partial diagnostics prevented a successful connection");
                    check(report.isAuthenticationRequested() == authenticate && report.isAuthenticated() == authenticate, "Authentication choice was lost");
                    check(authenticationCalls.get() == previousAuthenticationCalls + (authenticate ? 1 : 0),
                            "Credentials were resolved outside the opted-in probe");
                    check(report.isTlsActive() && report.getTlsDetails().isEmpty(), "Missing TLS metadata was invented");
                    check(report.getAuthenticationMechanism() == null, "An unobserved AUTH mechanism was invented");
                    check(report.getBeforeTls().isEmpty(), "A plaintext snapshot was invented for this TLS-only provider");
                    check(report.getAfterTls().isPresent() == capabilitiesAvailable, "Unknown capabilities became an empty known snapshot");
                    check(report.getEffectiveCapabilities().isPresent() == capabilitiesAvailable, "Effective capabilities misrepresented missing facts");
                    if (capabilitiesAvailable) {
                        check(report.getEffectiveCapabilities().orElseThrow().supports("X-FIXTURE"), "An unknown extension was lost");
                        check(report.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize() == 4096,
                                "The observed SIZE limit was lost");
                    } else {
                        check(report.toString().contains("After TLS: not available"), "Unknown capabilities were not explained");
                    }
                    check(report.getGreeting().equals("220 fixture\\r\\nsecond line"), "Adapter display fields were not escaped");
                    check(report.toString().contains("TLS details: not available"), "Missing TLS metadata was not explained");
                }
            }
            final int before = authenticationCalls.get();
            final var sample = new org.simplejavamail.api.email.Recipient(null, "orders@example.org", null, null);
            final var unsupported = mailer.sync().probe().withAuthentication().recipients(java.util.List.of(sample));
            check(!unsupported.getConnectionReport().isSupported(), "The older adapter only supports connection probes");
            check(authenticationCalls.get() == before, "Unsupported checks must skip authentication");
            check(observerCalls.get() == 0, "Connection probes must not invoke a mail-send observer");
        }
    }

    private static void verifyFailuresAndRecovery(final boolean async) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        try (Mailer mailer = mailer(source, new AtomicInteger())) {
            for (final String failure : List.of("connect", "close", "both")) {
                source.getProperties().setProperty("fixture.capabilities", "true");
                source.getProperties().setProperty("fixture.fail.connect", Boolean.toString(!"close".equals(failure)));
                source.getProperties().setProperty("fixture.fail.close", Boolean.toString(!"connect".equals(failure)));
                final SmtpConnectionReport report = probeAndCheckIsolation(mailer, source, async, false);
                check(!report.isSuccessful() && report.isSupported(), "A provider failure became success or unsupported");
                check(report.getFailurePhase() == ("close".equals(failure) ? SmtpConnectionPhase.CLOSE : SmtpConnectionPhase.CONNECT),
                        "Cleanup erased the first failure phase");
                check(report.getEffectiveCapabilities().isPresent() == "close".equals(failure), "Cleanup lost facts or connection failure invented them");
                if ("both".equals(failure)) {
                    check(report.getWarnings().stream().anyMatch(warning -> warning.contains("also failed during cleanup")),
                            "Secondary cleanup failure was lost");
                }
            }
            source.getProperties().remove("fixture.fail.connect");
            source.getProperties().remove("fixture.fail.close");
            check(probeAndCheckIsolation(mailer, source, async, false).isSuccessful(), "Earlier failures leaked into a later probe");

            source.getProperties().setProperty("fixture.fail.adapter", "true");
            final int previousTransports = FixtureTransport.CREATED.size();
            final SmtpConnectionReport adapterFailure = probe(mailer, async, false);
            check(!adapterFailure.isSuccessful() && adapterFailure.getFailurePhase() == SmtpConnectionPhase.SETUP,
                    "An adapter setup exception escaped the report contract");
            check(FixtureTransport.CREATED.size() == previousTransports, "Failed setup opened a transport");
            assertSafeText(adapterFailure);
        }
    }

    private static void verifyUnsupportedProviderDoesNotConnect(final boolean async) throws Exception {
        final Session source = sourceSession(new AtomicInteger());
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", "example.UnclaimedTransport", "fixture", "1"));
        final int previousTransports = FixtureTransport.CREATED.size();
        try (Mailer mailer = mailer(source, new AtomicInteger())) {
            final SmtpConnectionReport report = probe(mailer, async, false);
            check(!report.isSupported() && !report.isSuccessful(), "The adapter claimed an unrelated provider");
            check(FixtureTransport.CREATED.size() == previousTransports, "An unsupported provider caused a fallback connection");
            check(report.getEffectiveCapabilities().isEmpty(), "An unsupported provider gained invented capabilities");
        }
    }

    private static SmtpConnectionReport probeAndCheckIsolation(final Mailer mailer, final Session source,
            final boolean async, final boolean authenticate) throws Exception {
        final Properties originalProperties = (Properties) source.getProperties().clone();
        final Provider originalProvider = source.getProvider("smtp");
        final int previousTransports = FixtureTransport.CREATED.size();
        final Thread callerThread = Thread.currentThread();
        final SmtpConnectionReport report = probe(mailer, async, authenticate);
        check(FixtureTransport.CREATED.size() == previousTransports + 1, "A probe must own exactly one new transport");
        final FixtureTransport transport = FixtureTransport.CREATED.get(previousTransports);
        check(transport.connectionCalls == 1 && transport.closeCalls == 1 && transport.closed,
                "The connector or cleanup did not run exactly once before completion");
        check((transport.connectionThread != callerThread) == async, "The execution view did not preserve thread semantics");
        check(transport.probeSession != source && transport.probeSession.getProperties() != source.getProperties(), "The caller's Session was used directly");
        check(transport.probeSession.getProperties().get("fixture.shared.hook") == source.getProperties().get("fixture.shared.hook"),
                "A caller-owned hook was copied or replaced");
        check(!transport.probeSession.getDebug(), "The dedicated Session leaked debug authentication output");
        check(source.getProperties().equals(originalProperties) && source.getDebug() && source.getProvider("smtp") == originalProvider,
                "Probing mutated the caller's configuration, debug mode or provider registration");
        check(!report.getCompletedAt().isBefore(report.getStartedAt()), "Probe timestamps are reversed");
        assertSafeText(report);
        return report;
    }

    private static SmtpConnectionReport probe(final Mailer mailer, final boolean async, final boolean authenticate) throws Exception {
        return async ? (authenticate ? mailer.async().probe().withAuthentication() : mailer.async().probe()).connection().get(5, SECONDS) : (authenticate ? mailer.sync().probe().withAuthentication() : mailer.sync().probe()).connection();
    }

    private static Mailer mailer(final Session source, final AtomicInteger observerCalls) {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(source)
                .withDebugConfig(SessionDebugConfig.builder().withEnabled(true).build()).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> observerCalls.incrementAndGet()).build()).buildMailer();
    }

    private static Session sourceSession(final AtomicInteger authenticationCalls) throws Exception {
        final Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty("mail.smtp.port", "2465");
        properties.setProperty("mail.smtp.user", FixtureTransport.USER);
        properties.setProperty("mail.smtp.auth", "true");
        properties.setProperty("mail.debug.auth", "true");
        properties.put("fixture.shared.hook", new Object());
        final Session source = Session.getInstance(properties, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                authenticationCalls.incrementAndGet();
                return new PasswordAuthentication(FixtureTransport.USER, FixtureTransport.PASSWORD);
            }
        });
        source.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", FixtureTransport.class.getName(), "fixture", "1"));
        return source;
    }

    private static void assertSafeText(final SmtpConnectionReport report) {
        check(!report.toString().contains(FixtureTransport.USER) && !report.toString().contains(FixtureTransport.PASSWORD),
                "Provider credentials or raw failures leaked into the report");
    }

    private static void assertAngusIsAbsent() throws Exception {
        try {
            Class.forName("org.eclipse.angus.mail.smtp.SMTPTransport");
            throw new AssertionError("The fixture must run without Angus");
        } catch (ClassNotFoundException expected) {
            // Absence is intentional: this process is the cross-provider compatibility boundary.
        }
    }

    private static void check(final boolean condition, final String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
