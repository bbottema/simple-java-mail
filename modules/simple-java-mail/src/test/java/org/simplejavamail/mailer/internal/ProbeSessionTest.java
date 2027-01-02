package org.simplejavamail.mailer.internal;

import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.config.ConfigLoader;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY;
import static testutil.smtp.SmtpTestTls.testKeyStore;
import static testutil.smtp.SmtpTestTls.tlsContext;

@Timeout(25)
@SuppressWarnings({"try", "serial"})
class ProbeSessionTest {
    private static final String TIMEOUT = "mail.smtp.timeout";
    private static final String CONNECT_TIMEOUT = "mail.smtp.connectiontimeout";
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final Email INVOICE = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
    private static final ConnectionPoolConfig COLD = ConnectionPoolConfig.builder().withCoreSize(0).build();

    enum Lookup { CONVERTER, LOCKED_SETTING, INHERITED_SETTING }

    @ParameterizedTest
    @EnumSource(value = ProbeCaptureRace.Capture.class, names = {"PREVIEW", "VIA_OTHER"})
    void offlineCaptureRefusesChecksBeforeTheFirstRelay(final ProbeCaptureRace.Capture capture) throws Exception {
        assertThat(IsolatedDiagnostic.run(ProbeCaptureRace.class, capture.name(), null))
                .containsEntry("nested", "refused").containsEntry("checks", "done");
    }

    @ParameterizedTest
    @EnumSource(ProbeRouteClosure.Owner.class)
    void aClosingRouteStillOwesAnAnswer(final ProbeRouteClosure.Owner owner) throws Exception {
        ProbeRouteClosure.check(owner, false, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retirementBeforeAdmissionOnlyStopsDependentRoutes(final boolean recipients) throws Exception {
        ProbeRouteClosure.closeBeforeEntry(true, recipients);
        ProbeRouteClosure.closeBeforeEntry(false, recipients);
    }

    @ParameterizedTest
    @EnumSource(Lookup.class)
    void interruptedLookupStopsBothKindsOfProbe(final Lookup lookup) throws Exception {
        checkLookup(lookup, true, true, null);
        checkLookup(lookup, false, true, null);
    }

    @ParameterizedTest
    @EnumSource(Lookup.class)
    void identicalSettingsWithoutInterruptionReachEveryRelay(final Lookup lookup) throws Exception {
        checkLookup(lookup, true, false, null);
        checkLookup(lookup, false, false, null);
    }

    /** A already answered. Interrupt B before login and check both B's socket and the decision to visit C. */
    static void checkLookup(final Lookup lookup, final boolean recipients, final boolean interrupt,
            final ExecutionScenario.Replay replay) throws Exception {
        final var settings = new LookupSettings(lookup, interrupt);
        final var factory = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.extraproperties." + TIMEOUT, "2000",
                "simplejavamail.locked.extraproperties." + CONNECT_TIMEOUT, "2000")).load());
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var last = mailer(c, null);
             var middle = factory.mailerBuilder(session(b, settings)).withConnectionPoolConfig(COLD)
                     .withFailoverMailer(last, FailoverPolicy.builder().build()).buildMailer();
             var first = mailer(a, middle)) {
            final MailRouteReport<?> report;
            final boolean restored;
            settings.arm();
            try {
                final var probe = first.sync().probe().allRoutes();
                report = recipients ? probe.recipients(INVOICE) : probe.connection();
            } finally {
                settings.armed = false;
                restored = Thread.interrupted();
            }
            if (replay != null) {
                replay.observe("connection", b.connectionCount() == 0 ? "skipped" : "started");
                replay.observe("next", c.connectionCount() == 0 ? "skipped" : "requested");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
            }
            assertThat(settings.firstKey).as("first lookup").isNotNull();
            assertThat(settings.secondKey).as("next application callback").isNotNull();
            if (lookup == Lookup.INHERITED_SETTING) {
                assertThat(settings.secondKey).isEqualTo(settings.firstKey);
            } else if (lookup == Lookup.LOCKED_SETTING) {
                assertThat(settings.secondKey).isNotEqualTo(settings.firstKey);
            }
            assertThat(settings.cleared).isEqualTo(interrupt);
            assertThat(report.getRoutes()).hasSize(3);
            assertThat(report.getRoutes().get(0).getResult()).isPresent();
            assertThat(a.connectionCount()).isOne();
            assertThat(b.connectionCount()).as("interrupted destination").isEqualTo(interrupt ? 0 : 1);
            assertThat(c.connectionCount()).as("following destination").isEqualTo(interrupt ? 0 : 1);
            assertThat(report.getRoutes().get(2).getResult().isEmpty()).isEqualTo(interrupt);
            assertThat(report.isSuccessful()).isEqualTo(!interrupt);
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(restored).isEqualTo(interrupt);
            if (recipients && !interrupt) {
                assertThat(b.commands()).contains("RCPT TO:<buyer@example.org>");
                assertThat(c.commands()).contains("RCPT TO:<buyer@example.org>");
            }
        }
    }

    private static Mailer mailer(final RecordingSmtpServer relay, final Mailer next) {
        final var builder = MAIL.mailerBuilder(session(relay, new Properties())).withConnectionPoolConfig(COLD);
        if (next != null) {
            builder.withFailoverMailer(next, FailoverPolicy.builder().build());
        }
        return builder.buildMailer();
    }

    static Session session(final RecordingSmtpServer relay, final Properties properties) {
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty("mail.smtp.port", Integer.toString(relay.port()));
        properties.setProperty("mail.smtp.localhost", "probe.example.test");
        properties.setProperty(TIMEOUT, "2000");
        properties.setProperty(CONNECT_TIMEOUT, "2000");
        return Session.getInstance(properties);
    }

    @ParameterizedTest
    @CsvSource({"smtp, smtp", "smtp, smtps", "smtps, smtp", "smtps, smtps"})
    void aProviderClassSelectorCannotRedirectEitherProbe(final String protocol, final String providerProtocol) throws Exception {
        final boolean implicitTls = "smtps".equals(providerProtocol);
        final var tls = tlsContext(testKeyStore());
        final RecordingSmtpServer.Conversation conversation = (peer, connection) -> {
            if (implicitTls) { peer.upgradeToTls(tls); }
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer);
        };
        try (var configured = new RecordingSmtpServer(conversation); var other = new RecordingSmtpServer(conversation)) {
            final Properties settings = new Properties();
            settings.setProperty("mail.transport.protocol", protocol);
            for (String name : List.of("smtp", "smtps")) {
                final String prefix = "mail." + name;
                settings.setProperty(prefix + ".host", "localhost");
                settings.put(prefix + ".port", name.equals(protocol) ? configured.port() : other.port());
                settings.setProperty(prefix + ".localhost", "probe.example.test");
                settings.put(prefix + ".ssl.socketFactory", tls.getSocketFactory());
            }
            final Session source = Session.getInstance(settings);
            // Jakarta Mail resolves the class by name, even if it is registered for the other protocol.
            settings.setProperty("mail." + protocol + ".class", source.getProvider(providerProtocol).getClassName());
            final Provider selected = source.getProvider(protocol);
            assertThat(selected.getProtocol()).isEqualTo(providerProtocol);
            try (var sender = MAIL.mailerBuilder(source).withConnectionPoolConfig(COLD).buildMailer()) {
                final var original = Map.copyOf(settings);
                final var connection = sender.sync().probe().connection();
                final var recipients = sender.async().probe().recipients(INVOICE).get();
                assertThat(other.connectionCount()).as(other.commands().toString()).isZero();
                assertThat(settings).isEqualTo(original);
                assertThat(source.getProvider(protocol)).isSameAs(selected);
                if (protocol.equals(providerProtocol)) {
                    assertThat(connection.isSuccessful()).as(connection.toString()).isTrue();
                    assertThat(recipients.isSuccessful()).as(recipients.toString()).isTrue();
                    assertThat(configured.connectionCount()).isEqualTo(2);
                    assertThat(configured.commands()).contains("RCPT TO:<buyer@example.org>");
                } else {
                    assertUnsupportedProvider(connection, recipients, protocol, configured.port());
                    assertThat(configured.connectionCount()).isZero();
                }
                // Ordinary Jakarta Mail transport creation keeps the requested protocol in its URL.
                sender.sync().testConnection();
                sender.sync().sendMail(INVOICE);
                assertThat(configured.messages()).hasSize(1);
                assertThat(other.connectionCount()).isZero();
            }
        }
    }

    @Test
    void aStoreCannotServeAsAProbeTransport() throws Exception {
        try (var relay = new RecordingSmtpServer()) {
            final Session source = session(relay, new Properties());
            final var store = new Provider(Provider.Type.STORE, "smtp", "fixture.Store", "fixture", "1");
            source.addProvider(store);
            source.setProvider(store);
            try (var sender = MAIL.mailerBuilder(source).withConnectionPoolConfig(COLD).buildMailer()) {
                assertUnsupportedProvider(sender.sync().probe().connection(), sender.sync().probe().recipients(INVOICE), "smtp", relay.port());
                assertThat(relay.connectionCount()).isZero();
            }
        }
    }

    private static void assertUnsupportedProvider(final SmtpConnectionReport connection, final SmtpRecipientProbeReport recipients,
            final String protocol, final int port) {
        for (var report : List.of(connection, recipients.getConnectionReport())) {
            assertThat(report.isSupported()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
            assertThat(report.getFailureDescription()).contains("mail.transport.protocol");
            assertThat(report.getProtocol()).isEqualTo(protocol);
            assertThat(report.getHost()).isEqualTo("localhost");
            assertThat(report.getPort()).isEqualTo(port);
        }
        assertThat(recipients.getSenderResponse()).isEmpty();
        assertThat(recipients.getRecipientResults()).singleElement().satisfies(recipient ->
                assertThat(recipient.getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED));
    }

    /** The caller supplies the same values throughout. Only the location of the second read changes. */
    private static final class LookupSettings extends Properties {
        private final Lookup lookup;
        private final boolean interrupt;
        private boolean armed;
        private String firstKey;
        private String secondKey;
        private boolean cleared;

        private LookupSettings(final Lookup lookup, final boolean interrupt) {
            super(new Properties());
            this.lookup = lookup;
            this.interrupt = interrupt;
        }

        private void arm() {
            if (lookup == Lookup.INHERITED_SETTING) {
                defaults.put(TIMEOUT, remove(TIMEOUT));
                defaults.put(CONNECT_TIMEOUT, remove(CONNECT_TIMEOUT));
            }
            armed = true;
        }

        @Override public Object get(final Object key) {
            final Object value = super.get(key);
            if (armed && (lookup == Lookup.CONVERTER ? MIMEMESSAGE_CONVERTER_KEY.equals(key) : isTimeout(key))) {
                onRead((String) key);
            }
            return value;
        }

        @Override public String getProperty(final String key) {
            final String value = super.getProperty(key);
            if (armed && lookup == Lookup.INHERITED_SETTING && isTimeout(key)) {
                onRead(key);
            }
            return value;
        }

        private static boolean isTimeout(final Object key) {
            return TIMEOUT.equals(key) || CONNECT_TIMEOUT.equals(key);
        }

        private void onRead(final String key) {
            if (firstKey == null) {
                firstKey = key;
                if (interrupt) {
                    Thread.currentThread().interrupt();
                }
            } else if (secondKey == null) {
                secondKey = key;
                cleared = Thread.interrupted();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void liveCaptureRefusesNestedChecksAndRestoresTheThreadAfterward(final boolean failCapture) throws Exception {
        final var settings = new CaptureSettings();
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD).buildMailer();
             var target = MAIL.mailerBuilder(session(b, new Properties())).withConnectionPoolConfig(COLD)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            settings.onCapture = () -> {
                assertThatThrownBy(target.sync()::testConnection).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(target.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> target.sync().probe().allRoutes().recipients(INVOICE)).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(target.async().probe().connection()::join).hasCauseInstanceOf(IllegalStateException.class);
                if (failCapture) {
                    throw new IllegalStateException("No route metadata");
                }
            };
            final var report = first.sync().probe().allRoutes().recipients(INVOICE);
            assertThat(settings.onCapture).isNull();
            assertThat(report.isSuccessful()).isEqualTo(!failCapture);
            assertThat(a.connectionCount()).isEqualTo(failCapture ? 0 : 1);
            assertThat(b.connectionCount()).isZero();
            assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
        }
    }

    enum ProviderStep {
        BIND("socketFactory", "socketFactory.transport"),
        FIND("socketFactory.transport", "socketFactory"),
        ENVELOPE("dsn.ret", "dsn.notify");

        private final String first;
        private final String second;

        ProviderStep(final String first, final String second) {
            this.first = "mail.smtp." + first;
            this.second = "mail.smtp." + second;
        }
    }

    @ParameterizedTest
    @EnumSource(ProviderStep.class)
    void aProviderLookupCannotLoseInterruptionBeforeTheNextEffect(final ProviderStep step) throws Exception {
        checkProviderLookup(step, false);
        checkProviderLookup(step, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedTransportConstructionKeepsAnEarlierInterruption(final boolean recipients) throws Exception {
        checkFailedConstruction(recipients, false);
        checkFailedConstruction(recipients, true);
    }

    private static void checkFailedConstruction(final boolean recipients, final boolean interrupt) throws Exception {
        final var settings = new ProviderSettings(ProviderStep.BIND, interrupt, true);
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var next = mailer(b, null);
             var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            final MailRouteReport<?> report;
            final boolean restored;
            try {
                final var probe = first.sync().probe().allRoutes();
                report = recipients ? probe.recipients(INVOICE) : probe.connection();
            } finally {
                restored = Thread.interrupted();
            }
            assertThat(settings.failed).isTrue();
            final var result = report.getRoutes().get(0).getResult().orElseThrow();
            if (recipients) {
                final var sample = (SmtpRecipientProbeReport) result;
                assertThat(sample.isInterrupted()).isEqualTo(interrupt);
                assertThat(sample.getConnectionReport().isInterrupted()).isEqualTo(interrupt);
            } else {
                assertThat(((SmtpConnectionReport) result).isInterrupted()).isEqualTo(interrupt);
            }
            assertThat(settings.cleared.get()).isEqualTo(interrupt);
            assertThat(a.connectionCount()).isZero();
            assertThat(b.connectionCount()).isEqualTo(interrupt ? 0 : 1);
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(restored).isEqualTo(interrupt);
        }
    }

    private static void checkProviderLookup(final ProviderStep step, final boolean interrupt) throws Exception {
        final var settings = new ProviderSettings(step, interrupt, false);
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var next = mailer(b, null);
             var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            final MailRouteReport<SmtpRecipientProbeReport> report;
            final boolean restored;
            try {
                report = first.sync().probe().allRoutes().recipients(INVOICE);
            } finally {
                restored = Thread.interrupted();
            }
            final var result = report.getRoutes().get(0).getResult().orElseThrow();
            assertThat(result.isInterrupted()).isEqualTo(interrupt);
            assertThat(result.getConnectionReport().isInterrupted()).isEqualTo(interrupt && step != ProviderStep.ENVELOPE);
            assertThat(settings.set).isTrue();
            assertThat(settings.cleared.get()).isEqualTo(interrupt);
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(restored).isEqualTo(interrupt);
            if (interrupt) {
                assertThat(a.connectionCount()).isEqualTo(step == ProviderStep.ENVELOPE ? 1 : 0);
                assertThat(a.commands()).noneMatch(command -> command.startsWith("MAIL") || command.startsWith("RCPT"));
                assertThat(b.connectionCount()).isZero();
                assertThat(report.isSuccessful()).isFalse();
                assertThat(report.getRoutes().get(0).getResult().orElseThrow().getRecipientResults())
                        .singleElement().satisfies(answer -> assertThat(answer.getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED));
            } else {
                assertThat(report.isSuccessful()).isTrue();
                assertThat(a.commands()).contains("RCPT TO:<buyer@example.org>");
                assertThat(b.commands()).contains("RCPT TO:<buyer@example.org>");
            }
        }
    }

    /** The probe works on a clone. Both copies share the observations, but only the clone runs the callbacks. */
    private static final class ProviderSettings extends Properties {
        private final ProviderStep step;
        private final boolean interrupt;
        private final boolean failLookup;
        private final AtomicBoolean set = new AtomicBoolean();
        private final AtomicBoolean cleared = new AtomicBoolean();
        private final AtomicBoolean failed = new AtomicBoolean();
        private boolean isolated;
        private boolean verifierInstalled;

        private ProviderSettings(final ProviderStep step, final boolean interrupt, final boolean failLookup) {
            this.step = step;
            this.interrupt = interrupt;
            this.failLookup = failLookup;
        }

        @Override public Object put(final Object key, final Object value) {
            if ("mail.smtp.ssl.hostnameverifier".equals(key) && isolated) {
                verifierInstalled = true;
            }
            return super.put(key, value);
        }

        @Override public Object setProperty(final String key, final String value) {
            if ("mail.debug.auth.password".equals(key)) {
                isolated = true;
            }
            return super.setProperty(key, value);
        }

        @Override public Object get(final Object key) {
            final Object result = super.get(key);
            if (isolated && (step == ProviderStep.BIND || step == ProviderStep.FIND && verifierInstalled)) {
                interruptBetween(key);
            }
            return result;
        }

        @Override public String getProperty(final String key) {
            final String result = super.getProperty(key);
            if (step == ProviderStep.ENVELOPE && isolated) {
                interruptBetween(key);
            }
            return result;
        }

        private void interruptBetween(final Object key) {
            if (step.first.equals(key) && !set.get()) {
                set.set(true);
                if (interrupt) {
                    Thread.currentThread().interrupt();
                }
            } else if (step.second.equals(key) && set.get()) {
                if (Thread.interrupted()) {
                    cleared.set(true);
                }
                if (failLookup) {
                    failed.set(true);
                    throw new IllegalStateException("Setting no longer available");
                }
            }
        }
    }

    @Test
    void returnFromTheSettingsGetterBeforeTestingEvenAnIndependentMailer() throws Exception {
        final var settings = new CaptureSettings();
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD).buildMailer();
             var target = mailer(b, null)) {
            settings.onCapture = () -> assertThatThrownBy(target.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
            assertThat(first.previewDeliveryEnvelope(INVOICE).getRecipients()).hasSize(1);
            assertThat(settings.onCapture).isNull();
            assertThat(a.connectionCount()).isZero();
            assertThat(b.connectionCount()).isZero();
            assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
        }
    }

    private static final class CaptureSettings extends Properties {
        private Runnable onCapture;

        @Override public String getProperty(final String key) {
            if (onCapture != null && "mail.transport.protocol".equals(key)) {
                final Runnable callback = onCapture;
                onCapture = null;
                callback.run();
            }
            return super.getProperty(key);
        }
    }
}
