package org.simplejavamail.mailer.internal;

import com.sanctionco.jmail.JMail;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.ProbeSessionTest.session;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Force application callbacks inside the settings copy, before the next provider action. */
@Timeout(30)
@SuppressWarnings({"try", "serial"})
class ProbeSettingsTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final Email INVOICE = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
    private static final ConnectionPoolConfig COLD = ConnectionPoolConfig.builder().withCoreSize(0).build();
    private static final FailoverPolicy POLICY = FailoverPolicy.builder().build();

    enum Copy { PREVIEW, REHEARSAL, VALIDATION, SHUTDOWN }

    @Test
    void validatorCanRunACheckAsSoonAsTheLiveCopyReturns() throws Exception {
        final var settings = new CopySettings();
        final var checked = new AtomicBoolean();
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var target = MAIL.mailerBuilder(session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer()) {
            final var validation = ValidationConfig.builder().withEmailValidator(JMail.validator().withRule(address -> {
                if (checked.compareAndSet(false, true)) {
                    assertThat(settings.callback).isNull();
                    assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
                }
                return true;
            })).build();
            try (var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD)
                    .withValidationConfig(validation).buildMailer()) {
                settings.callback = () -> assertThatThrownBy(target.sync()::testConnection).isInstanceOf(IllegalStateException.class);
                first.validate(INVOICE);
                assertThat(checked).isTrue();
                assertThat(a.connectionCount()).isZero();
                assertThat(b.connectionCount()).isOne();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Copy.class)
    void onlyTheSettingsCallbackCannotStartAnotherCheck(final Copy copy) throws Exception {
        final var settings = new CopySettings();
        final var independent = new AtomicReference<CompletableFuture<SmtpConnectionReport>>();
        final var inline = mock(ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(inline).execute(any(Runnable.class));
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD).buildMailer();
             var target = MAIL.mailerBuilder(session(b, new Properties())).withConnectionPoolConfig(COLD)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inline).build()).buildMailer();
             var worker = MAIL.mailerBuilder(session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer()) {
            settings.callback = () -> {
                assertThatThrownBy(target.sync()::testConnection).isInstanceOf(IllegalStateException.class);
                assertThat(target.previewDeliveryEnvelope(INVOICE).getRecipients()).hasSize(1);
                assertThatThrownBy(() -> target.sync().probe().allRoutes().connection()).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(target.async().probe().recipients(INVOICE)::join).hasCauseInstanceOf(IllegalStateException.class);
                assertThat(b.connectionCount()).isZero();
                independent.set(worker.async().probe().connection());
            };
            exerciseCopy(first, copy);
            assertThat(settings.callback).isNull();
            assertThat(await(independent.get(), "independent worker").isSuccessful()).isTrue();
            assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
            assertThat(a.connectionCount()).isZero();
            assertThat(b.connectionCount()).isEqualTo(2);
        }
    }

    private static void exerciseCopy(final Mailer mailer, final Copy copy) throws Exception {
        switch (copy) {
            case PREVIEW:
                assertThat(mailer.previewDeliveryEnvelope(INVOICE).getRecipients()).hasSize(1);
                break;
            case REHEARSAL:
                mailer.rehearse(INVOICE);
                break;
            case VALIDATION:
                mailer.validate(INVOICE);
                break;
            case SHUTDOWN:
                await(mailer.closeAsync(), "settings frozen");
                break;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failingCopyRestoresTheEnclosingRule(final boolean fatal) throws Exception {
        final var outer = new CopySettings();
        final var inner = new CopySettings();
        try (var relay = new RecordingSmtpServer();
             var first = MAIL.mailerBuilder(session(relay, outer)).withConnectionPoolConfig(COLD).buildMailer();
             var second = MAIL.mailerBuilder(session(relay, inner)).withConnectionPoolConfig(COLD).buildMailer()) {
            inner.callback = () -> {
                if (fatal) {
                    throw new AssertionError("copy failed");
                }
                throw new IllegalStateException("copy failed");
            };
            outer.callback = () -> {
                assertThatThrownBy(() -> second.rehearse(INVOICE)).isInstanceOf(fatal ? AssertionError.class : MailerException.class);
                assertThatThrownBy(second.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
            };
            first.rehearse(INVOICE);
            assertThat(inner.callback).isNull();
            assertThat(relay.connectionCount()).isZero();
            assertThat(second.sync().probe().connection().isSuccessful()).isTrue();
        }
    }

    @Test
    void unrelatedCheckIsRefusedBeforeInsideAndAfterTheInnerCopy() throws Exception {
        final var outer = new CopySettings();
        final var inner = new CopySettings();
        try (var relay = new RecordingSmtpServer();
             var first = MAIL.mailerBuilder(session(relay, outer)).withConnectionPoolConfig(COLD).buildMailer();
             var second = MAIL.mailerBuilder(session(relay, inner)).withConnectionPoolConfig(COLD).buildMailer();
             var other = MAIL.mailerBuilder(session(relay, new Properties())).withConnectionPoolConfig(COLD).buildMailer()) {
            final Runnable check = () -> assertThatThrownBy(other.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
            inner.callback = check;
            outer.callback = () -> {
                check.run();
                second.rehearse(INVOICE);
                check.run();
            };
            first.rehearse(INVOICE);
            assertThat(inner.callback).isNull();
            assertThat(relay.connectionCount()).isZero();
            assertThat(other.sync().probe().connection().isSuccessful()).isTrue();
            assertThat(relay.connectionCount()).isOne();
        }
    }

    private static final class CopySettings extends Properties {
        private Runnable callback;

        @Override public synchronized Object clone() {
            if (callback != null) {
                final Runnable current = callback;
                callback = null;
                current.run();
            }
            return super.clone();
        }
    }

    enum Boundary { CLONE, INHERITED, TLS_COPY, SCHEDULER, FACTORY }
    enum Signal { NONE, RETAINED, CONSUMED, CONSUMED_AND_FAILED, FAILURE }

    @ParameterizedTest
    @EnumSource(Boundary.class)
    void interruptionSurvivesTheNextCallback(final Boundary boundary) throws Exception {
        for (Signal signal : Signal.values()) {
            inspect(boundary, signal, true, true, null);
            if (boundary == Boundary.FACTORY || boundary == Boundary.SCHEDULER) {
                inspect(boundary, signal, false, true, null);
            } else {
                inspect(boundary, signal, true, false, null);
            }
        }
    }

    @Test
    void aConsumedStopPreventsCredentialAccess() throws Exception {
        for (Signal signal : new Signal[]{Signal.NONE, Signal.CONSUMED}) {
            final var settings = new PairedSettings(Boundary.INHERITED, signal);
            final var requests = new AtomicInteger();
            try (var relay = new RecordingSmtpServer()) {
                final var source = session(relay, settings);
                settings.setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
                settings.setProperty("mail.smtp.user", "user@example.org");
                try (var mailer = MAIL.mailerBuilder(source).withConnectionPoolConfig(COLD).withOAuth2AccessTokenProvider(() -> {
                    requests.incrementAndGet();
                    throw new IllegalStateException("End the test before connecting");
                }).buildMailer()) {
                    settings.armed = true;
                    final boolean restored;
                    try {
                        mailer.sync().probe().withAuthentication().recipients(INVOICE);
                    } finally {
                        settings.armed = false;
                        restored = Thread.interrupted();
                    }
                    assertThat(settings.second).isTrue();
                    assertThat(requests).hasValue(signal == Signal.NONE ? 1 : 0);
                    assertThat(restored).isEqualTo(signal == Signal.CONSUMED);
                    assertThat(relay.connectionCount()).isZero();
                }
            }
        }
    }

    static String replayPreparation(final ExecutionScenario.Replay replay) throws Exception {
        return inspect(Boundary.INHERITED, Signal.CONSUMED, true, true, replay);
    }

    private static String inspect(final Boundary boundary, final Signal signal, final boolean recipients, final boolean all,
            final ExecutionScenario.Replay replay) throws Exception {
        final var settings = new PairedSettings(boundary, signal);
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var source = MAIL.mailerBuilder().withSMTPServer("localhost", a.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).withConnectionPoolConfig(COLD).buildMailer();
             var next = MAIL.mailerBuilder(session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer()) {
            if (boundary == Boundary.FACTORY || boundary == Boundary.SCHEDULER) {
                settings.copyManagedSettings(source);
            }
            try (var first = MAIL.mailerBuilder(session(a, settings)).withConnectionPoolConfig(COLD)
                    .withFailoverMailer(next, POLICY).buildMailer()) {
                settings.armed = true;
                final boolean restored;
                final boolean success;
                final MailRouteReport<?> report;
                try {
                    if (all) {
                        final var probe = first.sync().probe().allRoutes();
                        report = recipients ? probe.recipients(INVOICE) : probe.connection();
                        success = report.isSuccessful();
                    } else {
                        report = null;
                        success = first.sync().probe().recipients(INVOICE).isSuccessful();
                    }
                } finally {
                    settings.armed = false;
                    restored = Thread.interrupted();
                }
                if (replay != null) {
                    replay.observe("connection", a.connectionCount() == 0 ? "skipped" : "started");
                    replay.observe("next", b.connectionCount() == 0 ? "skipped" : "requested");
                    replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
                }
                assertThat(settings.second).as("both callbacks %s %s", boundary, signal).isTrue();
                assertThat(settings.cleared.get()).isEqualTo(signal == Signal.CONSUMED || signal == Signal.CONSUMED_AND_FAILED);
                assertThat(a.connectionCount()).as("first relay %s %s", boundary, signal).isEqualTo(signal == Signal.NONE ? 1 : 0);
                assertThat(b.connectionCount()).as("later relay %s %s", boundary, signal).isEqualTo(all && !settings.interrupt ? 1 : 0);
                assertThat(success).isEqualTo(signal == Signal.NONE);
                assertThat(restored).isEqualTo(settings.interrupt);
                if (report != null) {
                    assertThat(report.isInterrupted()).isEqualTo(settings.interrupt);
                    assertThat(report.getRoutes()).hasSize(2);
                }
                if (recipients) {
                    assertThat(a.commands().contains("RCPT TO:<buyer@example.org>")).isEqualTo(signal == Signal.NONE);
                    assertThat(b.commands().contains("RCPT TO:<buyer@example.org>")).isEqualTo(all && !settings.interrupt);
                }
                return settings.inheritedLookup.get();
            }
        }
    }

    /** Cloned Properties share only the counters. The first call returns with the interrupt flag set. */
    private static final class PairedSettings extends Properties {
        private static final String SCHEDULER = "mail.smtp.executor.writetimeout";
        private static final String HOST = "mail.smtp.socks.host";
        private final AtomicBoolean first = new AtomicBoolean();
        private final AtomicReference<String> inheritedLookup = new AtomicReference<>();
        private final AtomicBoolean second = new AtomicBoolean();
        private final AtomicBoolean cleared = new AtomicBoolean();
        private final Boundary boundary;
        private final Signal signal;
        private final boolean interrupt;
        private boolean armed;
        private boolean isolated;
        private boolean bindingFactory;
        private boolean checkedScheduler;

        private PairedSettings(final Boundary boundary, final Signal signal) {
            super(new Properties());
            defaults.setProperty("customer.first", "1");
            defaults.setProperty("customer.second", "2");
            this.boundary = boundary;
            this.signal = signal;
            interrupt = signal != Signal.NONE && signal != Signal.FAILURE;
        }

        private void copyManagedSettings(final Mailer source) {
            final Properties original = source.getSession().getProperties();
            put(SCHEDULER, original.get(SCHEDULER));
            put("mail.smtp.socketFactory", original.get("mail.smtp.socketFactory"));
            setProperty("mail.smtp.writetimeout", "2000");
        }

        @Override public Object clone() {
            final Object copy = super.clone();
            if (armed && boundary == Boundary.CLONE) {
                start();
            }
            return copy;
        }

        @Override public Set<String> stringPropertyNames() {
            if (armed && boundary == Boundary.CLONE && first.get()) {
                finish();
            }
            return super.stringPropertyNames();
        }

        @Override public String getProperty(final String key) {
            final String result = super.getProperty(key);
            if (armed && (boundary == Boundary.INHERITED && key.startsWith("customer.")
                    || boundary == Boundary.TLS_COPY && isolated && (key.endsWith(".ssl.protocols") || key.endsWith(".ssl.ciphersuites"))
                    || boundary == Boundary.FACTORY && bindingFactory && HOST.equals(key))) {
                if (first.get()) {
                    finish();
                } else {
                    if (result != null && !containsKey(key)) {
                        inheritedLookup.set(key);
                    }
                    start();
                }
            }
            return result;
        }

        @Override public Object setProperty(final String key, final String value) {
            if ("mail.debug.auth.password".equals(key) && armed) {
                isolated = true;
            }
            return super.setProperty(key, value);
        }

        @Override public Object get(final Object key) {
            final Object result = super.get(key);
            // The common TLS comparison precedes the adapter's own two reads during factory rebinding.
            if (isolated && "mail.smtp.socketFactory".equals(key)) { bindingFactory = true; }
            if (isolated && boundary == Boundary.SCHEDULER && SCHEDULER.equals(key)) {
                // Let the common copy check finish. Interrupt the adapter's own read before it installs the private scheduler.
                if (checkedScheduler) { start(); }
                checkedScheduler = true;
            }
            return result;
        }

        @Override public Object put(final Object key, final Object value) {
            if (isolated && boundary == Boundary.SCHEDULER && SCHEDULER.equals(key)) {
                finish();
            }
            return super.put(key, value);
        }

        private void start() {
            if (first.compareAndSet(false, true) && interrupt) {
                Thread.currentThread().interrupt();
            }
        }

        private void finish() {
            if (second.compareAndSet(false, true)) {
                if (signal != Signal.RETAINED) {
                    cleared.set(Thread.interrupted());
                }
                if (signal == Signal.CONSUMED_AND_FAILED || signal == Signal.FAILURE) {
                    throw new IllegalStateException("Setting no longer available");
                }
            }
        }
    }
}
