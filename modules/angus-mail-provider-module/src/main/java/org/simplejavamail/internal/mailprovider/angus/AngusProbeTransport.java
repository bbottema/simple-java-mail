package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.internal.util.ServerPublicKeyMismatchException;
import org.simplejavamail.api.mailer.SmtpCapabilities;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter.Connector;
import org.simplejavamail.internal.util.SmtpProbeReports;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;

/**
 * Captures only greeting, EHLO and terminal AUTH facts through supported Angus hooks. One instance belongs to one
 * dedicated probe; it is never registered in a Session, leased from a pool, or used to submit a message.
 */
final class AngusProbeTransport extends SMTPTransport {
    private enum Login { NONE, PENDING, REFUSED, AUTHENTICATED }

    private final SmtpConnectionReport.SmtpConnectionReportBuilder report;
    private final List<String> warnings = new ArrayList<>();
    private final AngusProbeTlsObserver tlsObserver;
    private final boolean authenticationRequested;
    @Nullable private final AngusSocketFactory socketFactory;
    @Nullable private final AngusWriteTimeoutScheduler writeTimeoutScheduler;
    @Nullable private AngusWriteTimeoutScheduler.Lease writeTimeoutLease;
    @Nullable private Socket rawSocket;
    private SmtpConnectionPhase phase;
    private SmtpConnectionPhase failurePhase;
    private boolean awaitingGreeting = true;
    private Login login = Login.NONE;
    private boolean awaitingQuit;
    @Nullable private String cleanupProblem;
    private boolean settingUp;
    private boolean greeted;
    private boolean startTlsAttempted;
    private final boolean useDuplexConnection;
    private final ProbeInterruption interruption;

    AngusProbeTransport(final Session session, final String protocol, final boolean authenticate) {
        this(session, protocol, authenticate, new ProbeInterruption());
    }

    AngusProbeTransport(final Session session, final String protocol, final boolean authenticate,
            final ProbeInterruption interruption) {
        super(session, new URLName(protocol, null, -1, null, null, null), protocol, protocol.equals("smtps"));
        this.interruption = interruption;
        // Angus selects its TLS engine only on the duplex connection path. A probe sends no pipelined envelope.
        final String selected = interruption.read(() -> session.getProperty("mail." + protocol + ".class"));
        useDuplexConnection = AngusMailTransportLifecycleAdapter.supportsDuplexConnections(selected);
        interruption.observe();
        authenticationRequested = authenticate;
        phase = authenticate ? SmtpConnectionPhase.AUTHENTICATION : SmtpConnectionPhase.CONNECT;
        report = SmtpProbeReports.begin(session, authenticate, interruption::observe).supported(true);
        tlsObserver = new AngusProbeTlsObserver(session, protocol, interruption);
        interruption.observe();
        socketFactory = AngusSocketFactory.find(session.getProperties(), "mail." + protocol, interruption::observe);
        interruption.observe();
        writeTimeoutScheduler = AngusWriteTimeoutScheduler.find(session.getProperties(), protocol);
        interruption.observe();
    }

    @Override
    protected boolean isPipeliningCompatible() {
        return useDuplexConnection;
    }

    /** The MAIL FROM submitter parameter uses the same xtext encoding as Angus's ordinary submission. */
    static String encodeSubmitter(final String submitter, final boolean smtpUtf8) {
        return xtext(submitter, smtpUtf8);
    }

    void connectForProbe(final Connector connector) throws MessagingException {
        // The last diagnostic hook can trigger a custom setter after the initial copy was checked.
        phase = SmtpConnectionPhase.SETUP;
        interruption.requireActiveSetup();
        interruption.verifySetup();
        interruption.requireActiveSetup();
        phase = authenticationRequested ? SmtpConnectionPhase.AUTHENTICATION : SmtpConnectionPhase.CONNECT;
        try {
            connector.connect(this);
        } finally {
            observeInterruption();
        }
        report.connected(true).tlsActive(isSSL()).authenticated(login == Login.AUTHENTICATED);
        if (authenticationRequested && login != Login.AUTHENTICATED && failurePhase == null) {
            fail(SmtpConnectionPhase.AUTHENTICATION, "The connection opened, but authentication was not confirmed. "
                    + "Check the advertised AUTH mechanisms and your credential configuration.");
        }
    }

    /** The next provider call, including ordinary socket cleanup, can consume the thread flag. */
    boolean observeInterruption() {
        return interruption.observe();
    }

    void recordFailure(final Throwable failure) {
        // Jakarta Mail may ask for fresh credentials after a refusal. Stopping that callback can hide the original exception.
        if (login == Login.REFUSED) {
            fail(SmtpConnectionPhase.AUTHENTICATION, SmtpProbeReports.describeFailure(SmtpConnectionPhase.AUTHENTICATION, failure));
            return;
        }
        // STARTTLS can wrap the stop several times. SASL can return a login failure without its cause.
        if (failurePhase == null && phase != SmtpConnectionPhase.CLOSE
                && (interruption.stoppedSetup() || failure instanceof CancellationException && observeInterruption())) {
            report.failureDescription("The connection check was interrupted.");
            return;
        }
        if (tlsObserver.keyMismatch()) {
            fail(phase, ServerPublicKeyMismatchException.DESCRIPTION);
            return;
        }
        // No AUTH command is sent when client/server mechanisms do not overlap.
        final SmtpConnectionPhase failedPhase = failure instanceof AuthenticationFailedException ? SmtpConnectionPhase.AUTHENTICATION : phase;
        fail(failedPhase, SmtpProbeReports.describeFailure(failedPhase, failure));
    }

    void closeProbe() {
        try {
            close();
        } catch (MessagingException | RuntimeException ignored) {
            // Recorded at the close boundary, even when Angus itself was the caller.
        }
        // A nested close can finish before the original command's failure is known.
        if (cleanupProblem != null) {
            reportCleanup(cleanupProblem, "Closing the dedicated connection also failed. The first failure is retained.");
        }
        if (interruption.socketCloseFailed()) {
            reportCleanup("The attempt to close the dedicated socket failed. Its final state is unknown.",
                    "Closing the dedicated socket also failed. Its final state is unknown.");
        }
        if (interruption.socketStatusFailed()) {
            final String status = "The socket status check failed during cleanup.";
            // A successful fallback close must not turn a local stop into a failed SMTP step.
            if (failurePhase == null && !interruption.stoppedSetup()) {
                fail(SmtpConnectionPhase.CLOSE, status);
            } else {
                warnings.add(status);
            }
        }
    }

    private void reportCleanup(final String problem, final String secondary) {
        if (failurePhase == null) {
            fail(SmtpConnectionPhase.CLOSE, problem);
        } else {
            warnings.add(secondary);
        }
    }

    private void recordDisposalFailure(final Throwable failure) {
        // The socket owner supplies more precise evidence than the exception propagated through Angus.
        if (!interruption.socketStatusFailed() && !interruption.socketCloseFailed()) {
            recordCleanupFailure(failure);
        }
    }

    private void recordCleanupFailure(final Throwable failure) {
        if (cleanupProblem == null) {
            cleanupProblem = SmtpProbeReports.describeFailure(SmtpConnectionPhase.CLOSE, failure);
        }
    }

    @Override
    public synchronized void close() throws MessagingException {
        // Angus can call back into close while parsing a malformed reply, before our read finally runs.
        observeInterruption();
        final SmtpConnectionPhase enclosing = phase;
        phase = SmtpConnectionPhase.CLOSE;
        try {
            closeTransport(enclosing != SmtpConnectionPhase.CLOSE);
        } catch (MessagingException | RuntimeException | Error failure) {
            recordDisposalFailure(failure);
            throw failure;
        } finally {
            awaitingQuit = false;
            phase = enclosing;
            observeInterruption();
        }
    }

    private void closeTransport(final boolean ownsResources) throws MessagingException {
        Throwable primaryFailure = null;
        try {
            super.close();
        } catch (MessagingException | RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            observeInterruption();
            if (ownsResources) {
                if (primaryFailure == null) {
                    releaseConnectionResources();
                } else {
                    releaseAfterFailure(primaryFailure);
                }
            }
        }
    }

    SmtpConnectionReport report() {
        final List<String> notes = new ArrayList<>(warnings);
        notes.addAll(tlsObserver.getWarnings());
        return report.tlsDetails(tlsObserver.getDetails()).completedAt(Instant.now()).warnings(notes).build();
    }

    private void fail(final SmtpConnectionPhase failedPhase, final String description) {
        if (failurePhase == null) {
            failurePhase = failedPhase;
            report.failurePhase(failedPhase).failureDescription(description);
        }
    }

    @Override
    protected synchronized boolean protocolConnect(final String host, final int port, final String user, final String password)
            throws MessagingException {
        interruption.requireActiveSetup();
        resetConnectionFacts();
        phase = SmtpConnectionPhase.CONNECT;
        if (writeTimeoutLease == null && writeTimeoutScheduler != null) {
            writeTimeoutLease = writeTimeoutScheduler.retainConnection();
        }
        final AngusSocketFactory.SocketTracker previous = socketFactory == null ? null : socketFactory.bind(socket -> rawSocket = socket);
        try {
            settingUp = true;
            final boolean connected = super.protocolConnect(host, port, user, password);
            if (!connected) {
                phase = SmtpConnectionPhase.AUTHENTICATION;
                releaseConnectionResources();
            }
            return connected;
        } catch (MessagingException | RuntimeException | Error failure) {
            observeInterruption();
            releaseAfterFailure(failure);
            throw failure;
        } finally {
            settingUp = false;
            if (socketFactory != null) {
                socketFactory.restore(previous);
            }
        }
    }

    private void releaseConnectionResources() throws MessagingException {
        observeInterruption();
        try {
            final Socket socket = rawSocket;
            rawSocket = null;
            if (socket != null) {
                interruption.closeSocket(socket);
            }
        } catch (IOException failure) {
            throw new MessagingException("Couldn't close the dedicated SMTP probe socket", failure);
        } finally {
            observeInterruption();
            releaseWriteTimeoutLease();
        }
    }

    private void releaseAfterFailure(final Throwable primaryFailure) {
        try {
            releaseConnectionResources();
        } catch (MessagingException | RuntimeException | Error cleanupFailure) {
            recordDisposalFailure(cleanupFailure);
            if (cleanupFailure != primaryFailure) {
                primaryFailure.addSuppressed(cleanupFailure);
            }
        }
    }

    private void releaseWriteTimeoutLease() {
        if (writeTimeoutLease != null) {
            final AngusWriteTimeoutScheduler.Lease lease = writeTimeoutLease;
            writeTimeoutLease = null;
            lease.close();
        }
    }

    private void resetConnectionFacts() {
        if (greeted) {
            warnings.add("The provider retried connection setup; the snapshots describe the final connection attempt.");
        }
        // Keep earlier cleanup visible without assigning its failure to the provider's new attempt.
        if (cleanupProblem != null) {
            warnings.add("Cleanup of an earlier connection attempt failed.");
        }
        if (interruption.socketCloseFailed()) {
            warnings.add("Closing the socket for an earlier connection attempt failed. Its final state is unknown.");
        }
        if (interruption.socketStatusFailed()) {
            warnings.add("The socket status check failed during cleanup of an earlier connection attempt.");
        }
        cleanupProblem = null;
        interruption.resetSocketFailures();
        greeted = false;
        awaitingGreeting = true;
        awaitingQuit = false;
        login = Login.NONE;
        startTlsAttempted = false;
        failurePhase = null;
        tlsObserver.reset();
        report.greeting(null).beforeTls(null).afterTls(null).tlsActive(false).tlsDetails(null)
                .startTlsAttempted(false).startTlsCompleted(false).authenticationMechanism(null).authenticated(false)
                .connected(false).failurePhase(null).failureDescription(null);
    }

    @Override
    protected int readServerResponse() throws MessagingException {
        // Connect or a challenge write can return interrupted. The read can consume that flag.
        // Finish the outstanding reply before checking permission for the next command.
        observeInterruption();
        final boolean quit = awaitingQuit;
        awaitingQuit = false;
        if (!quit && awaitingGreeting) {
            phase = SmtpConnectionPhase.GREETING;
        }
        final int code;
        try {
            code = super.readServerResponse();
        } catch (MessagingException | RuntimeException | Error failure) {
            if (quit) { recordCleanupFailure(failure); }
            throw failure;
        } finally {
            // In particular, SMTPTransport.close tears down the socket immediately after the QUIT reply.
            observeInterruption();
        }
        if (quit) {
            // Angus may ignore a refusal. When quitwait is disabled no read takes place.
            if (code != 221 && cleanupProblem == null) {
                cleanupProblem = "The relay did not confirm QUIT. Earlier replies are still available.";
            }
            return code;
        }
        if (awaitingGreeting) {
            awaitingGreeting = false;
            greeted = true;
            report.greeting(getLastServerResponse().trim()).tlsActive(isSSL());
        }
        if (login == Login.PENDING && code != 334) {
            if (code == 235) {
                login = Login.AUTHENTICATED;
            } else {
                login = code >= 400 && code < 600 ? Login.REFUSED : Login.NONE;
            }
        }
        return code;
    }

    @Override
    protected boolean ehlo(final String domain) throws MessagingException {
        phase = SmtpConnectionPhase.EHLO;
        final boolean succeeded = super.ehlo(domain);
        if (succeeded) {
            final SmtpCapabilities capabilities = AngusSmtpCapabilities.parse(getLastServerResponse(), warnings::add);
            if (isSSL()) {
                report.afterTls(capabilities);
            } else {
                report.beforeTls(capabilities);
            }
        } else if (startTlsAttempted) {
            fail(SmtpConnectionPhase.EHLO, "The server rejected EHLO on the TLS connection. "
                    + "Pre-TLS advertisements are historical only; current capabilities are unknown.");
            // Do not let Angus authenticate using the stale pre-TLS extension map it otherwise retains.
            throw new MessagingException("EHLO was rejected on the TLS connection");
        }
        if (succeeded && !isSSL() && getRequireStartTLS() && !supportsExtension("STARTTLS")) {
            phase = SmtpConnectionPhase.STARTTLS;
        }
        return succeeded;
    }

    @Override
    protected void helo(final String domain) throws MessagingException {
        phase = SmtpConnectionPhase.EHLO;
        super.helo(domain);
        warnings.add("The server accepted HELO instead of EHLO; extension capabilities are unknown.");
        if (getRequireStartTLS() && !isSSL()) {
            phase = SmtpConnectionPhase.STARTTLS;
        }
    }

    @Override
    protected void startTLS() throws MessagingException {
        // Angus can treat a 530 as a request to upgrade and try AUTH again, even if a stop now prevents that upgrade.
        login = Login.NONE;
        interruption.requireActiveSetup();
        phase = SmtpConnectionPhase.STARTTLS;
        startTlsAttempted = true;
        report.startTlsAttempted(true);
        super.startTLS();
        report.startTlsCompleted(true).tlsActive(true);
    }

    @Override
    protected void sendCommand(final String command) throws MessagingException {
        // A greeting or EHLO can finish after interruption. Do not start another setup step.
        // The envelope has its own checks and must still be able to reset and quit.
        // Angus may also send QUIT directly after a rejected greeting, outside close().
        final boolean quit = "QUIT".equals(command);
        if (settingUp && quit) {
            // This optional command follows a rejected greeting. Skipping it did not prevent the earlier greeting.
            if (observeInterruption()) { throw new CancellationException("The connection check was interrupted."); }
        } else if (settingUp) {
            interruption.requireActiveSetup();
        } else {
            // A cleanup writer can clear a signal that arrived during the outstanding read.
            observeInterruption();
        }
        observeAuthenticationCommand(command);
        try {
            super.sendCommand(command);
            awaitingQuit = quit;
        } catch (MessagingException | RuntimeException | Error failure) {
            if (quit) { recordCleanupFailure(failure); }
            throw failure;
        } finally {
            observeInterruption();
        }
    }

    @Override
    protected int simpleCommand(final byte[] command) throws MessagingException {
        // Angus sends challenge responses through a separate path that bypasses sendCommand(String).
        interruption.requireActiveSetup();
        // Only inspect the verb/mechanism prefix. Never decode or retain an initial response or challenge answer.
        observeAuthenticationCommand(new String(command, 0, Math.min(command.length, 32), StandardCharsets.US_ASCII));
        try {
            return super.simpleCommand(command);
        } finally {
            observeInterruption();
        }
    }

    private void observeAuthenticationCommand(final String command) {
        if (command.startsWith("AUTH ")) {
            phase = SmtpConnectionPhase.AUTHENTICATION;
            login = Login.PENDING;
            final int parameter = command.indexOf(' ', 5);
            final String mechanism = command.substring(5, parameter < 0 ? Math.min(command.length(), 25) : parameter);
            if (mechanism.matches("[A-Za-z0-9_-]{1,20}")) {
                report.authenticationMechanism(mechanism.toUpperCase(Locale.ROOT));
            }
        }
    }

}
