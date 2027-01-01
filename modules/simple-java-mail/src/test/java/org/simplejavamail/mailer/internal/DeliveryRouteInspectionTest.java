package org.simplejavamail.mailer.internal;

import com.sanctionco.jmail.JMail;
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
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.ScriptedSmtpServer;
import testutil.smtp.SmtpConversation;

import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitMonitor;

@Timeout(20)
class DeliveryRouteInspectionTest {

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email draft = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
    private final ConnectionPoolConfig coldPool = ConnectionPoolConfig.builder().withCoreSize(0).build();

    @Test
    void anAlreadyInterruptedCallerDoesNotStartATestOrProbe() throws Exception {
        final AtomicInteger logins = new AtomicInteger();
        try (Mailer mailer = diagnosticMailer(logins).buildMailer()) {
            final var probe = mailer.sync().probe().withAuthentication();
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(mailer.sync()::testConnection).isInstanceOf(CancellationException.class);
                assertThatThrownBy(probe::connection).isInstanceOf(CancellationException.class);
                assertThatThrownBy(() -> probe.recipients(draft)).isInstanceOf(CancellationException.class);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(logins).hasValue(0);
            } finally {
                Thread.interrupted();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void providerLookupAfterInvalidDraftCannotRestartAnInterruptedInspection(final boolean interrupt) throws Exception {
        checkInvalidDraft(interrupt, null);
    }

    void checkInvalidDraft(final boolean interrupt, final ExecutionScenario.Replay replay) throws Exception {
        final var settings = new DiagnosticSettings();
        final var validation = ValidationConfig.builder().withEmailValidator(JMail.validator().withRule(address -> {
            settings.validated = true;
            if (interrupt) {
                Thread.currentThread().interrupt();
            }
            return false;
        })).build();
        final var requests = new AtomicInteger();
        try (Mailer next = diagnosticMailer(requests).buildMailer();
             Mailer first = mail.mailerBuilder(Session.getInstance(settings)).withConnectionPoolConfig(coldPool)
                     .withValidationConfig(validation).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            final MailRouteReport<SmtpRecipientProbeReport> report;
            final boolean restored;
            try {
                report = first.sync().probe().withAuthentication().allRoutes().recipients(draft);
            } finally {
                restored = Thread.interrupted();
            }
            final var local = report.getRoutes().get(0).getResult().orElseThrow();
            assertThat(settings.validated).isTrue();
            assertThat(settings.consumed).as("flag cleared while determining provider support").isEqualTo(interrupt);
            assertThat(local.isInterrupted()).isEqualTo(interrupt);
            assertThat(local.getConnectionReport().isInterrupted()).as("draft stopped before setup").isFalse();
            assertThat(local.getConnectionReport().isSupported()).isTrue();
            assertThat(local.getConnectionReport().isConnected()).isFalse();
            if (replay != null) {
                replay.observe("next", requests.get() == 0 ? "skipped" : "requested");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
            }
            assertThat(requests).as("second relay's credential requests").hasValue(interrupt ? 0 : 1);
            assertThat(restored).isEqualTo(interrupt);
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(report.getRoutes().get(1).getResult().isEmpty()).isEqualTo(interrupt);
            assertThat(report.isSuccessful()).isFalse();
        }
    }

    @Test
    void routeCaptureCannotForgetAPreviouslyInterruptedCaller() throws Exception {
        final var settings = new DiagnosticSettings();
        final var requests = new AtomicInteger();
        try (Mailer next = diagnosticMailer(requests).buildMailer();
             Mailer first = mail.mailerBuilder(Session.getInstance(settings)).withConnectionPoolConfig(coldPool)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            settings.consumeOnLookup = true;
            Thread.currentThread().interrupt();
            final MailRouteReport<SmtpRecipientProbeReport> report;
            final boolean restored;
            try {
                report = first.sync().probe().withAuthentication().allRoutes().recipients(draft);
            } finally {
                restored = Thread.interrupted();
            }
            assertThat(requests).hasValue(0);
            assertThat(report.isInterrupted()).isTrue();
            assertThat(report.getRoutes()).hasSize(2).allSatisfy(route -> assertThat(route.getResult()).isEmpty());
            assertThat(restored).isTrue();
        }
    }

    enum LocalStep { ROUTE, ENDPOINT, ADDRESS, VALIDATED, SENDER, DISCOVERY, SESSION_WRITE }

    @ParameterizedTest
    @EnumSource(LocalStep.class)
    void aSuccessfulCallbackCannotLoseInterruptionBeforeTheNextCallback(final LocalStep step) throws Exception {
        checkLocalWork(step, true, null);
    }

    @ParameterizedTest
    @EnumSource(LocalStep.class)
    void uninterruptedLocalWorkStillChecksBothRelays(final LocalStep step) throws Exception {
        checkLocalWork(step, false, null);
    }

    LocalStep checkLocalWork(final LocalStep step, final boolean interrupt, final ExecutionScenario.Replay replay) throws Exception {
        final var calls = new LocalCallbacks(step, interrupt);
        final var validation = ValidationConfig.builder().withEmailValidator(JMail.validator().withRule(address -> {
            if (++calls.validations == 1) {
                calls.returnFrom(LocalStep.ADDRESS);
            } else {
                calls.consume();
                calls.returnFrom(LocalStep.VALIDATED);
            }
            return true;
        })).build();
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var next = mail.mailerBuilder(calls.session(b.port(), false)).withConnectionPoolConfig(coldPool).buildMailer();
             var first = mail.mailerBuilder(calls.session(a.port(), true)).withConnectionPoolConfig(coldPool)
                     .withValidationConfig(validation).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            calls.active = true;
            final MailRouteReport<SmtpRecipientProbeReport> report;
            final boolean restored;
            try {
                report = first.sync().probe().allRoutes().recipients(draft);
            } finally {
                calls.active = false;
                restored = Thread.interrupted();
            }
            if (replay != null) {
                replay.observe("connection", a.connectionCount() == 0 ? "skipped" : "started");
                replay.observe("next", b.connectionCount() == 0 ? "skipped" : "requested");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
            }
            assertThat(calls.reached).as("returned to SJM at %s", step).isEqualTo(step);
            final var local = report.getRoutes().get(0).getResult();
            final boolean skipped = interrupt && (step == LocalStep.ROUTE || step == LocalStep.ENDPOINT);
            assertThat(local.isEmpty()).as("skipped before this destination's check at %s", step).isEqualTo(skipped);
            if (!skipped) {
                final var result = local.orElseThrow();
                assertThat(result.isInterrupted()).as("recipient check at %s", step).isEqualTo(interrupt);
                final boolean setup = step == LocalStep.DISCOVERY || step == LocalStep.SESSION_WRITE;
                assertThat(result.getConnectionReport().isInterrupted()).as("connection setup at %s", step)
                        .isEqualTo(interrupt && setup);
                if (interrupt && !setup) {
                    assertThat(result.getConnectionReport().getFailureDescription()).contains("before connection setup");
                }
            }
            assertThat(a.connectionCount()).as("first relay, flag consumed: %s", calls.consumed).isEqualTo(interrupt ? 0 : 1);
            assertThat(b.connectionCount()).as("next relay").isEqualTo(interrupt ? 0 : 1);
            assertThat(report.isSuccessful()).isEqualTo(!interrupt);
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(restored).as("interrupt flag restored to caller").isEqualTo(interrupt);
            assertThat(report.getRoutes()).hasSize(2);
            if (interrupt) {
                assertThat(report.getRoutes().get(1).getResult()).isEmpty();
            } else {
                assertThat(a.commands()).contains("RCPT TO:<buyer@example.org>");
                assertThat(b.commands()).contains("RCPT TO:<buyer@example.org>");
            }
            return calls.reached;
        }
    }

    /** A later application call can use Thread.interrupted() even when the previous call returned normally. */
    private static final class LocalCallbacks {
        private final LocalStep step;
        private final boolean interrupt;
        private boolean active;
        private LocalStep reached;
        private boolean consumed;
        private int validations;

        private LocalCallbacks(final LocalStep step, final boolean interrupt) {
            this.step = step;
            this.interrupt = interrupt;
        }

        private void returnFrom(final LocalStep boundary) {
            if (active && reached == null && step == boundary) {
                reached = boundary;
                if (interrupt) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void consume() {
            if (active && reached != null) {
                consumed |= Thread.interrupted();
            }
        }

        private Session session(final int port, final boolean first) {
            final var settings = new Properties() {
                @Override public Object setProperty(final String key, final String value) {
                    final Object previous = super.setProperty(key, value);
                    if (first && "mail.transport.protocol".equals(key) && validations > 0) {
                        returnFrom(LocalStep.SESSION_WRITE);
                    } else if ("mail.smtp.auth".equals(key)) {
                        consume();
                    }
                    return previous;
                }

                @Override public Object get(final Object key) {
                    final Object value = super.get(key);
                    if (first && "mail.smtp.port".equals(key) && validations == 0) {
                        returnFrom(LocalStep.ROUTE);
                    }
                    return value;
                }

                @Override public String getProperty(final String key) {
                    final String value = super.getProperty(key);
                    if ("mail.transport.protocol".equals(key)) {
                        consume();
                        if (first && validations == 0) {
                            returnFrom(LocalStep.ENDPOINT);
                        }
                    } else if (first && "mail.smtp.host".equals(key)) {
                        consume();
                        if (validations > 0) {
                            returnFrom(LocalStep.DISCOVERY);
                        }
                    } else if (first && "mail.smtp.from".equals(key) && validations > 0) {
                        returnFrom(LocalStep.SENDER);
                    }
                    return value;
                }
            };
            settings.setProperty("mail.transport.protocol", "smtp");
            settings.setProperty("mail.smtp.host", "localhost");
            settings.setProperty("mail.smtp.port", Integer.toString(port));
            settings.setProperty("mail.smtp.localhost", "probe.example.test");
            return Session.getInstance(settings);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void credentialSettingsCannotLoseAnInterruptBetweenProviderAndFixedToken(final boolean interrupt) throws Exception {
        checkCredentialSettings(interrupt, null);
    }

    void checkCredentialSettings(final boolean interrupt, final ExecutionScenario.Replay replay) throws Exception {
        final var calls = new AtomicInteger();
        final var nextCalls = new AtomicInteger();
        final var lookups = new AtomicInteger();
        class CredentialSettings extends Properties {
            private boolean isolated;

            @Override public Object clone() {
                final var copy = (CredentialSettings) super.clone();
                copy.isolated = true;
                return copy;
            }

            @Override public Object get(final Object key) {
                final Object value = super.get(key);
                if (isolated && TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY.equals(key)) {
                    lookups.incrementAndGet();
                    if (interrupt) {
                        Thread.currentThread().interrupt();
                    }
                }
                return value;
            }

            @Override public String getProperty(final String key) {
                if (isolated && TransportStrategy.OAUTH2_TOKEN_PROPERTY.equals(key)) {
                    Thread.interrupted();
                }
                return super.getProperty(key);
            }
        }
        final var settings = new CredentialSettings();
        settings.setProperty("mail.transport.protocol", "smtp");
        settings.setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
        settings.setProperty("mail.smtp.user", "user@example.org");
        settings.setProperty("mail.smtp.host", "localhost");
        try (Mailer next = diagnosticMailer(nextCalls).buildMailer();
             Mailer first = mail.mailerBuilder(Session.getInstance(settings)).withConnectionPoolConfig(coldPool)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).withOAuth2AccessTokenProvider(() -> {
                         calls.incrementAndGet();
                         throw new IllegalStateException("Stop before opening a socket");
                     }).buildMailer()) {
            final MailRouteReport<SmtpConnectionReport> report;
            final boolean restored;
            try {
                report = first.sync().probe().withAuthentication().allRoutes().connection();
            } finally {
                restored = Thread.interrupted();
            }
            if (replay != null) {
                replay.observe("credentials", calls.get() == 0 ? "skipped" : "requested");
                replay.observe("next", nextCalls.get() == 0 ? "skipped" : "requested");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
            }
            assertThat(lookups).hasValue(1);
            assertThat(calls).hasValue(interrupt ? 0 : 1);
            assertThat(nextCalls).hasValue(interrupt ? 0 : 1);
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(restored).isEqualTo(interrupt);
        }
    }

    private static final class DiagnosticSettings extends Properties {
        private boolean validated;
        private boolean consumeOnLookup;
        private boolean consumed;

        private DiagnosticSettings() {
            setProperty("mail.transport.protocol", "smtp");
            setProperty("mail.smtp.host", "localhost");
            setProperty("mail.smtp.port", "2526");
        }

        @Override public String getProperty(final String key) {
            if ((validated || consumeOnLookup) && "mail.transport.protocol".equals(key)) {
                consumed |= Thread.interrupted();
            }
            return super.getProperty(key);
        }
    }

    enum Wait { DIAGNOSTIC, ADMISSION }
    enum Stop { INTERRUPT, INITIATOR, INTERMEDIATE, DESTINATION }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptedDuringSessionAccessSkipsCredentials(final boolean recipients) throws Exception {
        checkCredentialInterruption(recipients, false, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptedDuringTokenRequestSkipsTheNextRelay(final boolean recipients) throws Exception {
        checkCredentialInterruption(recipients, true, null);
    }

    @Test
    void aDifferentWorkersInterruptedWaitStillAllowsTheNextRelay() throws Exception {
        final var secondRequests = new AtomicInteger();
        try (Mailer second = diagnosticMailer(secondRequests).buildMailer();
             Mailer first = diagnosticMailer(new AtomicInteger()).withFailoverMailer(second, FailoverPolicy.builder().build())
                     .withOAuth2AccessTokenProvider(() -> {
                         throw new CompletionException(new InterruptedException("Another worker stopped"));
                     }).buildMailer()) {
            final var report = first.sync().probe().withAuthentication().allRoutes().connection();
            assertThat(report.isInterrupted()).isFalse();
            assertThat(secondRequests).hasValue(1);
        }
    }

    void checkCredentialInterruption(final boolean recipients, final boolean duringToken, final ExecutionScenario.Replay replay) throws Exception {
        final var started = new CountDownLatch(1);
        final var requests = new AtomicInteger();
        final var nextRequests = new AtomicInteger();
        try (Mailer next = diagnosticMailer(nextRequests).buildMailer();
             Mailer first = diagnosticMailer(requests).withFailoverMailer(next, FailoverPolicy.builder().build())
                     .withOAuth2AccessTokenProvider(() -> {
                         requests.incrementAndGet();
                         started.countDown();
                         try {
                             new CountDownLatch(1).await(5, SECONDS);
                         } catch (InterruptedException stopped) {
                             throw new IllegalStateException("Credential request interrupted", stopped);
                         }
                         throw new AssertionError("Expected the caller to be interrupted");
                     }).buildMailer()) {
            final var inspection = new FutureTask<MailRouteReport<?>>(() -> {
                final var probe = first.sync().probe().withAuthentication().allRoutes();
                return recipients ? probe.recipients(draft) : probe.connection();
            });
            final var caller = new Thread(inspection);
            if (duringToken) {
                caller.start();
                ReplayBarrier.await(started, "token requested");
                caller.interrupt();
            } else {
                final var session = first.getSession();
                synchronized (session) {
                    caller.start();
                    awaitMonitor(caller, session, Session.class, "getProvider");
                    caller.interrupt();
                }
            }
            final var report = inspection.get(8, SECONDS);
            if (replay != null) {
                replay.observe("credentials", requests.get() == 0 ? "skipped" : "requested");
                replay.observe("next", nextRequests.get() == 0 ? "skipped" : "requested");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "failed");
            }
            assertThat(requests).hasValue(duringToken ? 1 : 0);
            assertThat(nextRequests).hasValue(0);
            assertThat(report.isInterrupted()).isTrue();
            assertThat(report.isSuccessful()).isFalse();
            final Object result = report.getRoutes().get(0).getResult().orElseThrow();
            final SmtpConnectionReport setup = recipients
                    ? ((SmtpRecipientProbeReport) result).getConnectionReport() : (SmtpConnectionReport) result;
            assertThat(setup.getFailureDescription()).contains("interrupted");
            assertThat(setup.getFailurePhase()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void executorFailureOnlyWinsBeforePickup(final boolean inline) throws Exception {
        checkHandoff(inline, null);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void executorRejectsWhileWorkerAlreadyOwnsTheProbe(final boolean recipients, final boolean stop) throws Exception {
        final var executor = mock(ExecutorService.class);
        final var pickedUp = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var interrupted = new CompletableFuture<Boolean>();
        final var worker = Executors.newSingleThreadExecutor();
        doAnswer(call -> {
            final Runnable task = call.getArgument(0);
            worker.execute(() -> {
                task.run();
                // A thread waiting on the future can run a completion action. Sample the worker itself.
                interrupted.complete(Thread.currentThread().isInterrupted());
            });
            ReplayBarrier.await(pickedUp, "worker pickup");
            throw new RejectedExecutionException("late failure");
        }).when(executor).execute(any(Runnable.class));
        final Thread caller = Thread.currentThread();
        final var settings = new Properties() {
            @Override public String getProperty(final String key) {
                if ("mail.transport.protocol".equals(key) && Thread.currentThread() != caller && pickedUp.getCount() > 0) {
                    pickedUp.countDown();
                    ReplayBarrier.await(resume, "executor decision");
                    if (stop) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.getProperty(key);
            }
        };
        try (var a = new RecordingSmtpServer();
             var b = new RecordingSmtpServer();
             var second = mail.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(coldPool).buildMailer();
             var first = mail.mailerBuilder(ProbeSessionTest.session(a, settings)).withConnectionPoolConfig(coldPool)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                     .withFailoverMailer(second, FailoverPolicy.builder().build()).buildMailer()) {
            final var probe = first.async().probe().allRoutes();
            final CompletableFuture<? extends MailRouteReport<?>> future;
            try {
                future = recipients ? probe.recipients(draft) : probe.connection();
                assertThat(future).isNotDone();
            } finally {
                resume.countDown();
            }
            final var report = future.get(5, SECONDS);
            assertThat(interrupted.get(5, SECONDS)).isEqualTo(stop);
            assertThat(report.isSuccessful()).isEqualTo(!stop);
            assertThat(report.isInterrupted()).isEqualTo(stop);
            assertThat(report.getRoutes()).hasSize(2);
            assertThat(a.connectionCount()).isEqualTo(stop ? 0 : 1);
            assertThat(b.connectionCount()).isEqualTo(stop ? 0 : 1);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void lateExecutorRejectionCannotDiscardASuccessfulSupplierReturn() throws Exception {
        final var executor = mock(ExecutorService.class);
        final var pickedUp = new CompletableFuture<Thread>();
        final var suppliers = new CopyOnWriteArrayList<Thread>();
        final var supplying = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var worker = Executors.newSingleThreadExecutor();
        doAnswer(call -> {
            final Runnable task = call.getArgument(0);
            worker.execute(() -> {
                pickedUp.complete(Thread.currentThread());
                task.run();
            });
            ReplayBarrier.await(supplying, "waiting inside token supplier");
            throw new RejectedExecutionException("late failure");
        }).when(executor).execute(any(Runnable.class));
        try (var a = new RecordingSmtpServer((peer, ledger) -> {
            peer.startTls("250-localhost\r\n250 AUTH XOAUTH2");
            assertThat(peer.readLine().startsWith("AUTH XOAUTH2 ")).isTrue();
            peer.reply("235 authenticated");
            peer.quit();
        }); var mailer = mail.mailerBuilder().withSMTPServer("localhost", a.port(), "operator")
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                .withConnectionPoolConfig(coldPool)
                .withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(
                        testutil.smtp.SmtpTestTls.tlsContext(testutil.smtp.SmtpTestTls.testKeyStore()).getSocketFactory()).build())
                .withOAuth2AccessTokenProvider(() -> {
                    suppliers.add(Thread.currentThread());
                    supplying.countDown();
                    ReplayBarrier.await(resume, "executor rejected after pickup");
                    return "synthetic";
                }).buildMailer()) {
            final CompletableFuture<SmtpConnectionReport> result;
            try {
                result = mailer.async().probe().withAuthentication().connection();
                assertThat(suppliers).as("supplier entered before rejection").containsExactly(pickedUp.get(5, SECONDS));
                assertThat(result).isNotDone();
                assertThat(a.connectionCount()).isZero();
            } finally {
                resume.countDown();
            }
            assertThat(result.get(8, SECONDS).isSuccessful()).isTrue();
            assertThat(suppliers).as("one supplier call by the same worker").containsExactly(pickedUp.get(5, SECONDS));
            assertThat(a.connectionCount()).isOne();
        } finally {
            worker.shutdownNow();
            ReplayBarrier.awaitTermination(worker);
        }
    }

    @Test
    void retiringAMemberBeforeTheReplyStillRequiresClose() throws Exception {
        ProbeRouteClosure.retireBeforeReply();
    }

    void checkHandoff(final boolean inline, final ExecutionScenario.Replay replay) throws Exception {
        final var executor = mock(ExecutorService.class);
        final var queued = new CompletableFuture<Runnable>();
        final var requests = new AtomicInteger();
        doAnswer(call -> {
            final Runnable task = call.getArgument(0);
            assertThat(queued.complete(task)).as("single executor submission").isTrue();
            if (inline) {
                task.run();
            }
            throw new RejectedExecutionException("Failure during handoff");
        }).when(executor).execute(any(Runnable.class));
        try (Mailer mailer = diagnosticMailer(requests)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final var result = mailer.async().probe().withAuthentication().allRoutes().recipients(draft);
            if (!inline) {
                // An executor is allowed to discard its saved task forever.
                assertThat(result).isCompletedExceptionally();
            }
            assertThat(requests).as("credential requests at executor return").hasValue(inline ? 1 : 0);
            queued.get(5, SECONDS).run();
            if (replay != null) {
                replay.observe("work", requests.get() == 0 ? "skipped" : "started");
                replay.observe("outcome", result.isCompletedExceptionally() ? "rejected" : "reported");
            }
            assertThat(requests).hasValue(inline ? 1 : 0);
            if (inline) {
                assertThat(result.get(5, SECONDS).getRoutes().get(0).getResult()).isPresent();
            } else {
                assertThatThrownBy(result::join).hasCauseInstanceOf(MailSendRejectedException.class);
            }
        }
    }

    @Test
    void interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLoginForConnection() throws Exception {
        interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLogin(false);
    }

    @Test
    void interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLoginForRecipients() throws Exception {
        interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLogin(true);
    }

    private void interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLogin(final boolean recipients) throws Exception {
        checkWait(recipients, Wait.DIAGNOSTIC, Stop.INTERRUPT, null, null);
    }

    @Test
    void retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindingsForConnection() throws Exception {
        retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindings(false);
    }

    @Test
    void retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindingsForRecipients() throws Exception {
        retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindings(true);
    }

    private void retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindings(final boolean recipients) throws Exception {
        checkRetiringOwners(recipients, Wait.DIAGNOSTIC);
    }

    @Test
    void interruptionDuringAdmissionSkipsLoginForConnection() throws Exception {
        interruptionDuringAdmissionSkipsLogin(false);
    }

    @Test
    void interruptionDuringAdmissionSkipsLoginForRecipients() throws Exception {
        interruptionDuringAdmissionSkipsLogin(true);
    }

    private void interruptionDuringAdmissionSkipsLogin(final boolean recipients) throws Exception {
        checkWait(recipients, Wait.ADMISSION, Stop.INTERRUPT, null, null);
    }

    @Test
    void retirementDuringAdmissionSkipsLoginForConnection() throws Exception {
        retirementDuringAdmissionSkipsLogin(false);
    }

    @Test
    void retirementDuringAdmissionSkipsLoginForRecipients() throws Exception {
        retirementDuringAdmissionSkipsLogin(true);
    }

    private void retirementDuringAdmissionSkipsLogin(final boolean recipients) throws Exception {
        checkRetiringOwners(recipients, Wait.ADMISSION);
    }

    @Test
    void interruptDuringInitiatorReleasePreservesSuccessfulRoutesForConnection() throws Exception {
        interruptDuringInitiatorReleasePreservesSuccessfulRoutes(false);
    }

    @Test
    void interruptDuringInitiatorReleasePreservesSuccessfulRoutesForRecipients() throws Exception {
        interruptDuringInitiatorReleasePreservesSuccessfulRoutes(true);
    }

    private void interruptDuringInitiatorReleasePreservesSuccessfulRoutes(final boolean recipients) throws Exception {
        final var report = interruptDuringInitiatorRelease(recipients);
        assertThat(report.isSuccessful()).isFalse();
        assertThat(report.isInterrupted()).isTrue();
    }

    MailRouteReport<?> interruptDuringInitiatorRelease(final boolean recipients) throws Exception {
        return finishLastRoute(recipients, ReturnStop.INITIATOR, Closing.NEITHER, false);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void closingAfterLastAnswerPreservesBothRows(final boolean recipients, final boolean interrupt) throws Exception {
        final var report = finishLastRoute(recipients, interrupt ? ReturnStop.INITIATOR : ReturnStop.NONE, Closing.INITIATOR, false);
        assertThat(report.isSuccessful()).isEqualTo(!interrupt);
        assertThat(report.isInterrupted()).isEqualTo(interrupt);
    }

    @Test
    void interruptionDuringSecondConnectionReturnPreservesTheEarlierResult() throws Exception {
        final var report = finishLastRoute(false, ReturnStop.DESTINATION, Closing.NEITHER, false);
        final var b = (SmtpConnectionReport) report.getRoutes().get(1).getResult().orElseThrow();
        assertThat(b.isConnected()).isTrue();
        assertThat(b.isSuccessful()).isFalse();
    }

    @Test
    void interruptionDuringSecondRecipientReturnPreservesAcceptanceAndReset() throws Exception {
        final var report = finishLastRoute(true, ReturnStop.DESTINATION, Closing.NEITHER, false);
        final var b = (SmtpRecipientProbeReport) report.getRoutes().get(1).getResult().orElseThrow();
        assertThat(b.areAllRecipientsAccepted()).isTrue();
        assertThat(b.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(250);
        assertThat(b.isSuccessful()).isFalse();
    }

    @Test
    void bothScopesCanReturnNormally() throws Exception {
        assertThat(finishLastRoute(true, ReturnStop.NONE, Closing.NEITHER, false).isSuccessful()).isTrue();
        assertThat(finishLastRoute(false, ReturnStop.NONE, Closing.NEITHER, false).isSuccessful()).isTrue();
    }

    private enum ReturnStop { NONE, DESTINATION, INITIATOR }
    private enum Closing { NEITHER, INITIATOR, BOTH }

    @ParameterizedTest
    @CsvSource({"false,NONE", "true,NONE", "false,DESTINATION", "true,DESTINATION", "false,INITIATOR", "true,INITIATOR"})
    void bothClosingScopesDrainAtTheirOwnReturn(final boolean recipients, final ReturnStop stop) throws Exception {
        finishLastRoute(recipients, stop, Closing.BOTH, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEarlierQuitRefusalSurvivesInterruptionAtDestinationReturn(final boolean recipients) throws Exception {
        finishLastRoute(recipients, ReturnStop.DESTINATION, Closing.NEITHER, true);
    }

    /** B's own return precedes A's final return. Each owns a distinct result and a distinct lifecycle monitor. */
    private MailRouteReport<?> finishLastRoute(final boolean recipients, final ReturnStop stop, final Closing closing,
            final boolean refuseQuit) throws Exception {
        final var secondQuit = new CompletableFuture<Void>();
        final var allowQuit = new CompletableFuture<Void>();
        final var disconnected = new CompletableFuture<Void>();
        try (var a = new ScriptedSmtpServer(1, peer -> {
                 successfulExchange(peer, recipients);
                 peer.quit();
             });
             var b = new ScriptedSmtpServer(1, peer -> {
                 successfulExchange(peer, recipients);
                 peer.expect("QUIT");
                 secondQuit.complete(null);
                 ReplayBarrier.await(allowQuit, "allow B to answer QUIT");
                 peer.reply(refuseQuit ? "500 declined" : "221 bye");
                 peer.expectClosed();
                 disconnected.complete(null);
             });
             MailerImpl second = workingMailer(b, null);
             MailerImpl first = workingMailer(a, second)) {
            final var inspection = new FutureTask<>(() -> {
                final var probe = first.sync().probe().withAuthentication().allRoutes();
                final MailRouteReport<?> result = recipients ? probe.recipients(draft) : probe.connection();
                assertThat(Thread.currentThread().isInterrupted()).isEqualTo(stop != ReturnStop.NONE);
                return result;
            });
            final var caller = new ReturningCaller(inspection, stop, first, second);
            caller.start();
            final CompletableFuture<Void> closingA;
            final CompletableFuture<Void> closingB;
            try {
                ReplayBarrier.await(secondQuit, "B awaiting QUIT");
                synchronized (first.operations()) {
                    final CompletableFuture<Void> drainB;
                    synchronized (second.operations()) {
                        allowQuit.complete(null);
                        ReplayBarrier.await(disconnected, "B finished QUIT");
                        awaitMonitor(caller, second.operations(), MailSendOperations.class, "finished");
                        assertThat(caller.isInterrupted()).as("before B's return").isFalse();
                        assertThat(inspection.isDone()).as("inspection before B's return").isFalse();
                        assertThat(first.operations().isClosing()).isFalse();
                        if (closing == Closing.BOTH) {
                            closingB = second.closeAsync();
                            assertThat(second.operations().isClosing()).isTrue();
                            drainB = second.operations().shutdown();
                            assertThat(drainB).as("B before its own return").isNotDone();
                            assertThat(closingB).isNotDone();
                        } else {
                            closingB = null;
                            drainB = null;
                        }
                        if (stop == ReturnStop.DESTINATION) {
                            caller.interrupt();
                        }
                    }
                    awaitMonitor(caller, first.operations(), MailSendOperations.class, "finished");
                    assertThat(inspection.isDone()).as("inspection before A's return").isFalse();
                    assertThat(second.operations().isClosing()).isEqualTo(closing == Closing.BOTH);
                    if (drainB != null) {
                        assertThat(drainB).as("B returned while A is still held").isDone();
                    }
                    closingA = closing == Closing.NEITHER ? null : first.closeAsync();
                    assertThat(first.operations().isClosing()).isEqualTo(closing != Closing.NEITHER);
                    if (closingA != null) {
                        assertThat(first.operations().shutdown()).as("A before its final return").isNotDone();
                        assertThat(closingA).isNotDone();
                    }
                    if (stop == ReturnStop.INITIATOR) {
                        caller.interrupt();
                    }
                    assertThat(caller.requests).as("interrupt requests before A returns").isEqualTo(stop == ReturnStop.NONE ? 0 : 1);
                }
            } finally {
                allowQuit.complete(null);
            }
            final var report = ReplayBarrier.await(inspection, "aggregate after both returns");
            if (closingB != null) {
                ReplayBarrier.await(closingB, "B cleanup");
            }
            if (closingA != null) {
                ReplayBarrier.await(closingA, "A cleanup");
            }
            assertThat(report.isInterrupted()).as("aggregate after A's return").isEqualTo(stop != ReturnStop.NONE);
            assertThat(report.isSuccessful()).isEqualTo(stop == ReturnStop.NONE && !refuseQuit);
            assertThat(report.getRoutes()).hasSize(2);
            assertThat(report.getRoutes()).extracting(route -> route.getStage()).containsExactly(1, 2);
            assertThat(report.getRoutes()).extracting(route -> route.getSmtpPort()).containsExactly(a.port(), b.port());
            assertSuccessful(report.getRoutes().get(0).getResult().orElseThrow());
            assertSecondResult(report.getRoutes().get(1).getResult().orElseThrow(), stop, refuseQuit);
            return report;
        }
    }

    /** Observe the request itself. A later stop at the right monitor cannot prove where interrupt() was called. */
    private static final class ReturningCaller extends Thread {
        private final MailSendOperations expected;
        private int requests;

        private ReturningCaller(final Runnable inspection, final ReturnStop stop, final MailerImpl first, final MailerImpl second) {
            super(inspection, "returning inspection");
            expected = stop == ReturnStop.DESTINATION ? second.operations() : first.operations();
        }

        @Override public void interrupt() {
            if (Thread.currentThread() == this) {
                super.interrupt(); // The worker can restore its own flag.
                return;
            }
            assertThat(isInterrupted()).as("flag immediately before the request").isFalse();
            assertThat(ReplayBarrier.blockedAtMonitor(this, expected, MailSendOperations.class, "finished"))
                    .as("blocked in finished on the intended Mailer at interruption").isTrue();
            requests++;
            super.interrupt();
            assertThat(isInterrupted()).as("flag set under the return monitor").isTrue();
        }
    }

    private static void assertSecondResult(final Object result, final ReturnStop stop, final boolean refused) {
        final boolean interrupted = stop == ReturnStop.DESTINATION;
        final SmtpConnectionReport connection;
        if (result instanceof SmtpRecipientProbeReport) {
            final var recipients = (SmtpRecipientProbeReport) result;
            assertThat(recipients.getSenderResponse().orElseThrow().getReturnCode()).isEqualTo(250);
            assertThat(recipients.getRecipientResults()).singleElement()
                    .satisfies(reply -> assertThat(reply.getRcptResponse().orElseThrow().getReturnCode()).isEqualTo(250));
            assertThat(recipients.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(250);
            assertThat(recipients.isInterrupted()).as("B at release").isEqualTo(interrupted);
            assertThat(recipients.getConnectionReport().isInterrupted()).as("B setup already finished").isFalse();
            assertThat(recipients.isSuccessful()).as("B recipient result").isEqualTo(!interrupted && !refused);
            if (interrupted && !refused) {
                assertThat(recipients.getFailureDescription()).contains("interrupted");
            }
            connection = recipients.getConnectionReport();
        } else {
            connection = (SmtpConnectionReport) result;
            assertThat(connection.isInterrupted()).as("B at release").isEqualTo(interrupted);
            assertThat(connection.isSuccessful()).as("B connection result").isEqualTo(!interrupted && !refused);
            if (interrupted && !refused) {
                assertThat(connection.getFailureDescription()).contains("interrupted");
            }
        }
        assertThat(connection.isConnected()).isTrue();
        assertThat(connection.isAuthenticated()).isTrue();
        assertThat(connection.getFailurePhase()).as("B SMTP failure phase").isEqualTo(refused ? SmtpConnectionPhase.CLOSE : null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void intermediateRetirementAfterAdmissionLetsTheLastRelayFinish(final boolean recipients) throws Exception {
        final var report = retireDuringLastExchange(recipients);
        assertThat(report.isSuccessful()).isTrue();
        assertThat(report.isInterrupted()).isFalse();
    }

    /** Close B after C has received RCPT (or QUIT for a connection probe), before C answers. */
    MailRouteReport<?> retireDuringLastExchange(final boolean recipients) throws Exception {
        final var lastCommand = new CompletableFuture<String>();
        final var allowReply = new CompletableFuture<Void>();
        try (ScriptedSmtpServer earlier = twoHealthyRoutes(recipients, new CompletableFuture<>(), CompletableFuture.completedFuture(null));
             ScriptedSmtpServer lastRelay = holdLastReply(recipients, lastCommand, allowReply);
             MailerImpl last = workingMailer(lastRelay, null);
             MailerImpl middle = workingMailer(earlier, last);
             MailerImpl first = workingMailer(earlier, middle)) {
            final var probe = first.async().probe().withAuthentication().allRoutes();
            final var pending = recipients ? probe.recipients(draft) : probe.connection();
            try {
                assertThat(lastCommand.get(5, SECONDS)).as("C pending command")
                        .isEqualTo(recipients ? "RCPT TO:<buyer@example.org>" : "QUIT");
                assertThat(middle.operations().isClosing()).isFalse();
                middle.closeAsync().get(5, SECONDS);
                assertThat(first.operations().isClosing()).isFalse();
                assertThat(middle.operations().isClosing()).isTrue();
                assertThat(last.operations().isClosing()).isFalse();
                assertThat(pending).isNotDone();
            } finally {
                allowReply.complete(null);
            }
            final var report = pending.get(8, SECONDS);
            assertThat(report.getRoutes()).hasSize(3).allSatisfy(route -> assertSuccessful(route.getResult().orElseThrow()));
            return report;
        }
    }

    private void checkRetiringOwners(final boolean recipients, final Wait wait) throws Exception {
        for (Stop owner : List.of(Stop.INITIATOR, Stop.INTERMEDIATE, Stop.DESTINATION)) {
            checkWait(recipients, wait, owner, null, null);
        }
    }

    /** Hold B's last reply until capture is over. Otherwise the lifecycle monitor would stop C's snapshot instead. */
    void checkWait(final boolean recipients, final Wait wait, final Stop stop,
            final ExecutionScenario.Replay replay, final String scenario) throws Exception {
        final var secondQuit = new CompletableFuture<Void>();
        final var allowQuit = new CompletableFuture<Void>();
        final AtomicInteger lastLogins = new AtomicInteger();
        try (ScriptedSmtpServer relay = twoHealthyRoutes(recipients, secondQuit, allowQuit);
             MailerImpl last = (MailerImpl) diagnosticMailer(lastLogins).buildMailer();
             MailerImpl middle = workingMailer(relay, last);
             MailerImpl first = workingMailer(relay, middle)) {
            final FutureTask<MailRouteReport<?>> inspection = new FutureTask<>(() -> {
                final var probe = first.sync().probe().withAuthentication().allRoutes();
                final MailRouteReport<?> result = recipients ? probe.recipients(draft) : probe.connection();
                assertThat(Thread.currentThread().isInterrupted()).isEqualTo(stop == Stop.INTERRUPT);
                return result;
            });
            final Thread caller = new Thread(inspection);
            caller.start();
            final Object gate = wait == Wait.DIAGNOSTIC ? last.operations().connectionCheckLock : last.operations();
            final CompletableFuture<Void> closing;
            try {
                secondQuit.get(5, SECONDS);
                synchronized (gate) {
                    allowQuit.complete(null);
                    if (wait == Wait.DIAGNOSTIC) {
                        awaitMonitor(caller, gate, MailerImpl.class, "withConnectionCheck");
                    } else {
                        awaitMonitor(caller, gate, MailSendOperations.class, "enter");
                    }
                    assertThat(caller.isInterrupted()).as("before intervention at C").isFalse();
                    closing = stopWhileWaiting(stop, caller, first, middle, last, replay);
                    if (scenario != null) {
                        verifyBlockedScenario(scenario, gate, caller, first, middle, last);
                    }
                }
            } finally {
                allowQuit.complete(null);
            }
            final var report = inspection.get(8, SECONDS);
            assertThat(lastLogins).as("credential requests on C").hasValue(0);
            assertThat(report.isInterrupted()).isEqualTo(stop == Stop.INTERRUPT);
            assertThat(report.getRoutes()).hasSize(3);
            report.getRoutes().subList(0, 2).forEach(route -> assertSuccessful(route.getResult().orElseThrow()));
            final var skipped = report.getRoutes().get(2);
            if (replay != null) {
                ProbeHandoffTest.observeWaitingCheck(replay, report, closing, stop);
            }
            assertThat(report.isSuccessful()).isFalse();
            assertThat(skipped.getResult()).isEmpty();
            assertThat(skipped.getFailureDescription()).contains(stop == Stop.INTERRUPT ? "interrupted" : "no longer available");
            closing.get(5, SECONDS);
        }
    }

    private static void assertSuccessful(final Object report) {
        if (report instanceof SmtpRecipientProbeReport) {
            assertThat(((SmtpRecipientProbeReport) report).isSuccessful()).as("earlier recipients").isTrue();
        } else {
            assertThat(((SmtpConnectionReport) report).isSuccessful()).as("earlier connection").isTrue();
        }
    }

    /** The caller is still blocked at the verified monitor, so the intervening owner is observable here. */
    private static void verifyBlockedScenario(final String scenario, final Object gate, final Thread caller,
            final MailerImpl first, final MailerImpl middle, final MailerImpl last) {
        final boolean admission = scenario.startsWith("probe-admission-");
        assertThat(gate).as("monitor for " + scenario)
                .isSameAs(admission ? last.operations() : last.operations().connectionCheckLock);
        assertThat(first.operations().isClosing()).isEqualTo(scenario.equals("probe-drain"));
        assertThat(middle.operations().isClosing()).isEqualTo(scenario.endsWith("-retired"));
        assertThat(last.operations().isClosing()).isFalse();
        assertThat(caller.isInterrupted()).isEqualTo(scenario.equals("probe-wait") || scenario.endsWith("-interrupt"));
    }

    private static CompletableFuture<Void> stopWhileWaiting(final Stop stop, final Thread caller,
            final MailerImpl first, final MailerImpl middle, final MailerImpl last, final ExecutionScenario.Replay replay) throws Exception {
        switch (stop) {
            case INTERRUPT:
                caller.interrupt();
                return CompletableFuture.completedFuture(null);
            case INITIATOR:
                final var closing = first.closeAsync();
                assertThat(first.operations().isClosing()).isTrue();
                final var drain = first.operations().shutdown();
                if (replay != null) {
                    replay.observe("during", drain.isDone() ? "closed" : "pending");
                }
                assertThat(drain).isNotDone();
                return closing;
            case INTERMEDIATE:
                final var retired = middle.closeAsync();
                retired.get(5, SECONDS);
                return retired;
            case DESTINATION:
                // The cleanup thread may itself need the lifecycle monitor held by this test.
                return last.closeAsync();
            default:
                throw new AssertionError(stop);
        }
    }

    private MailerImpl workingMailer(final ScriptedSmtpServer relay, final Mailer next) {
        final var builder = mail.mailerBuilder().withSMTPServer("localhost", relay.port(), "probe-user", "probe-secret")
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionPoolConfig(coldPool);
        if (next != null) {
            builder.withFailoverMailer(next, FailoverPolicy.builder().build());
        }
        return (MailerImpl) builder.buildMailer();
    }

    /** A prior failure would conceal an inspection incorrectly reported as successful. */
    private static ScriptedSmtpServer twoHealthyRoutes(final boolean recipients, final CompletableFuture<Void> secondQuit,
            final CompletableFuture<Void> allowQuit) throws Exception {
        final var visits = new AtomicInteger();
        return new ScriptedSmtpServer(2, peer -> {
            successfulExchange(peer, recipients);
            peer.expect("QUIT");
            if (visits.incrementAndGet() == 2) {
                secondQuit.complete(null);
                allowQuit.get(8, SECONDS);
            }
            peer.reply("221 bye");
            peer.expectClosed();
        });
    }

    private static void successfulExchange(final SmtpConversation peer, final boolean recipients) throws Exception {
        peer.greet("250-localhost\r\n250 AUTH LOGIN");
        peer.authenticate();
        if (recipients) {
            peer.expect("MAIL FROM:<orders@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 OK");
        }
    }

    private static ScriptedSmtpServer holdLastReply(final boolean recipients, final CompletableFuture<String> command,
            final CompletableFuture<Void> allowReply) throws Exception {
        return new ScriptedSmtpServer(1, peer -> {
            peer.greet("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            if (recipients) {
                peer.expect("MAIL FROM:<orders@example.org>");
                peer.reply("250 OK");
            }
            command.complete(peer.readLine());
            allowReply.get(8, SECONDS);
            if (recipients) {
                peer.reply("250 OK");
                peer.expect("RSET");
                peer.reply("250 reset");
                peer.expect("QUIT");
            }
            peer.reply("221 bye");
            peer.expectClosed();
        });
    }

    @Test
    void aPeerCanRequestInitiatorShutdownAndReturnFromItsCredentialCallback() throws Exception {
        final var executor = Executors.newSingleThreadExecutor();
        final var first = new CompletableFuture<MailerImpl>();
        final var closing = new CompletableFuture<CompletableFuture<Void>>();
        try (Mailer peer = diagnosticMailer(new AtomicInteger()).withOAuth2AccessTokenProvider(() -> {
                 final var initiator = first.join();
                 closing.complete(initiator.closeAsync());
                 // The caller owns the worker, so only the inspection scope keeps the logical drain open.
                 assertThat(initiator.operations().shutdown()).isNotDone();
                 throw new IllegalStateException("Stop before opening a socket");
             }).buildMailer();
             MailerImpl initiator = (MailerImpl) diagnosticMailer(new AtomicInteger())
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                     .withFailoverMailer(peer, FailoverPolicy.builder().build()).buildMailer()) {
            first.complete(initiator);
            final var report = initiator.async().probe().withAuthentication().allRoutes().connection().get(5, SECONDS);
            assertThat(report.getRoutes()).hasSize(2).allSatisfy(route -> assertThat(route.getResult()).isPresent());
            closing.get(5, SECONDS).get(5, SECONDS);
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            executor.shutdownNow();
        }
    }

    private MailerRegularBuilder<?> diagnosticMailer(final AtomicInteger requests) {
        return mail.mailerBuilder().withSMTPServer("localhost", 1, "operator").withConnectionPoolConfig(coldPool)
                .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                    requests.incrementAndGet();
                    throw new IllegalStateException("Stop before opening a socket");
                });
    }

    @Test
    void theRouteIdentifiesTheEndpointActuallyInspected() throws Exception {
        try (Mailer mailer = diagnosticMailer(new AtomicInteger()).buildMailer()) {
            final Properties properties = mailer.getSession().getProperties();
            properties.setProperty("mail.smtp.host", "127.0.0.1");
            properties.setProperty("mail.smtp.port", "2527");
            final var route = mailer.sync().probe().withAuthentication().allRoutes().connection().getRoutes().get(0);
            assertThat(route.getSmtpHost()).isEqualTo("127.0.0.1").isEqualTo(route.getResult().orElseThrow().getHost());
            assertThat(route.getSmtpPort()).isEqualTo(2527).isEqualTo(route.getResult().orElseThrow().getPort());
        }
    }

    @Test
    void suppliedSessionUsesTheFallbackHostAndImplicitTlsPort() throws Exception {
        final Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.host", "relay.example.org");
        properties.setProperty("mail.smtp.ssl.enable", "true");
        try (Mailer mailer = mail.mailerBuilder(Session.getInstance(properties)).withConnectionPoolConfig(coldPool).buildMailer()) {
            final var route = mailer.previewDeliveryRoutes(draft).getRoutes().get(0);
            assertThat(route.getSmtpHost()).isEqualTo("relay.example.org");
            assertThat(route.getSmtpPort()).isEqualTo(465);
        }
    }

    @Test
    void aFailedOwnerLookupCannotDiscardOtherClusterFindingsOrExposeSessionDetails() throws Exception {
        final ConnectionPoolConfig pool = ConnectionPoolConfig.builder().withCoreSize(0).withClusterKey(UUID.randomUUID()).build();
        final var settings = new MemberSettings();
        try (Mailer first = diagnosticMailer(new AtomicInteger()).withConnectionPoolConfig(pool).buildMailer();
             MailerImpl peer = (MailerImpl) mail.mailerBuilder(Session.getInstance(settings)).withConnectionPoolConfig(pool).buildMailer()) {
            settings.owner = peer;
            try {
                final var preview = first.previewDeliveryRoutes(draft);
                assertThat(preview.getCommonDeliveryEnvelope()).isEmpty();
                assertThat(preview.getRoutes()).hasSize(2).filteredOn(r -> r.getResult().isPresent()).hasSize(1);
                final var report = first.sync().probe().withAuthentication().allRoutes().connection();
                assertThat(report.getRoutes()).hasSize(2).filteredOn(r -> r.getResult().isEmpty()).singleElement()
                        .satisfies(r -> assertThat(r.getFailureDescription()).contains("Session").doesNotContain("private"));
            } finally {
                settings.owner = null;
            }
        }
    }

    private static final class MemberSettings extends Properties {
        private volatile MailerImpl owner;

        private MemberSettings() {
            setProperty("mail.transport.protocol", "smtp");
            setProperty("mail.smtp.host", "localhost");
            setProperty("mail.smtp.port", "2526");
        }

        @Override
        public Object get(final Object key) {
            if (owner != null && MailerImpl.SESSION_OWNER.equals(key)) {
                assertThat(owner.operations().isCurrentOperation()).isTrue();
                throw new IllegalStateException("private Session information");
            }
            return super.get(key);
        }
    }

    @Test
    void aNewsDestinationHasAnActionableExplanationInBothInspections() throws Exception {
        final Email news = mail.emailBuilder().copying(draft).withHeader("Newsgroups", "private.news").buildEmail();
        final AtomicInteger logins = new AtomicInteger();
        try (Mailer mailer = diagnosticMailer(logins).buildMailer()) {
            final var route = mailer.previewDeliveryRoutes(news).getRoutes().get(0);
            assertThat(route.getFailureDescription()).contains("Newsgroups", "withOverrideReceivers").doesNotContain("private.news");
            final var probe = mailer.sync().probe().withAuthentication().recipients(news);
            assertThat(probe.getConnectionReport().isSupported()).isTrue();
            assertThat(probe.getConnectionReport().isConnected()).isFalse();
            assertThat(logins).hasValue(0);
            assertThat(probe.getFailureDescription()).isEqualTo(route.getFailureDescription());
        }
    }
}
