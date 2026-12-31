package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailFailureKind;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Properties;

/** Pins MIME preparation metadata independently of the sending Session's owner and resource lifetime. */
final class RehearsalSessionContext {
    private final Session sendingSession;
    private final String ownerProperty;
    private final MailSendOperations operations;
    private final Map<Thread, Integer> readers = new IdentityHashMap<>();
    @Nullable private Properties frozenProperties;
    @Nullable private Throwable captureFailure;

    RehearsalSessionContext(final Session sendingSession, final String ownerProperty, final MailSendOperations operations) {
        this.sendingSession = sendingSession;
        this.ownerProperty = ownerProperty;
        this.operations = operations;
    }

    Session capture() {
        return capture(SessionPropertyReader.DIRECT);
    }

    Session capture(final SessionPropertyReader lookup) {
        try {
            return quietMimeSession(copyPreparationSettings(lookup));
        } catch (RuntimeException failure) {
            throw new MailerException(MailFailureKind.PREPARATION,
                    "Unable to capture this Mailer's MIME preparation configuration", failure);
        }
    }

    private Properties copyPreparationSettings(final SessionPropertyReader lookup) {
        final Properties frozen;
        final Thread reader = Thread.currentThread();
        synchronized (this) {
            rethrowCaptureFailure();
            frozen = frozenProperties;
            if (frozen == null) { readers.merge(reader, 1, Integer::sum); }
        }
        if (frozen != null) { return SessionPropertyObservation.snapshot(frozen); }
        final Properties live;
        final Properties frozenDuringCopy;
        try {
            // Only a live copy can hold up retirement. A worker reading the frozen copy is independent.
            live = operations.onBorrowedWorker() ? operations.withinOperation(() -> captureProperties(lookup)) : captureProperties(lookup);
        } finally {
            synchronized (this) {
                frozenDuringCopy = frozenProperties;
                readers.compute(reader, (thread, depth) -> depth == 1 ? null : depth - 1);
                if (readers.isEmpty()) { notifyAll(); }
            }
        }
        // A callback in clone() can close the Mailer and then change the source before clone returns.
        return frozenDuringCopy == null ? live : SessionPropertyObservation.snapshot(frozenDuringCopy);
    }

    /**
     * Only the shutdown initiator freezes metadata. A callback may be holding the Session properties
     * while another reader needs them, so neither the initiator nor a reader waits for the other.
     * A launch retry keeps the original snapshot or failure.
     */
    void freezeForShutdown() {
        synchronized (this) {
            if (frozenProperties != null || captureFailure != null) { return; }
        }
        try {
            final Properties captured = captureProperties(SessionPropertyReader.DIRECT);
            synchronized (this) { frozenProperties = captured; }
        } catch (RuntimeException | Error failure) {
            synchronized (this) { captureFailure = failure; }
            if (failure instanceof Error) { throw (Error) failure; }
        }
    }

    boolean wouldBlockRetirement() {
        if (Thread.holdsLock(sendingSession.getProperties())) { return true; }
        synchronized (this) {
            return readers.containsKey(Thread.currentThread());
        }
    }

    /** After freeze, only earlier readers can still touch the live Session. Release it once they leave. */
    synchronized void awaitLiveCopies() throws InterruptedException {
        while (!readers.isEmpty()) { wait(); }
    }

    private Properties captureProperties(final SessionPropertyReader lookup) {
        final Properties properties = MailSendOperations.whileReadingSessionSettings(
                () -> SessionPropertyObservation.snapshot(sendingSession.getProperties(), lookup));
        properties.remove(ownerProperty);
        SessionBasedEmailToMimeMessageConverter.removeSendingContext(properties);
        return properties;
    }

    private void rethrowCaptureFailure() {
        if (captureFailure instanceof Error) { throw (Error) captureFailure; }
        if (captureFailure != null) { throw (RuntimeException) captureFailure; }
    }

    /** Session bootstrap logging is not part of rehearsal; retain the property view without enabling its debug output. */
    static Session quietMimeSession(final Properties properties) {
        final boolean suppliedDebug = properties.containsKey("mail.debug");
        final Object debug = properties.get("mail.debug");
        properties.setProperty("mail.debug", "false");
        try {
            return Session.getInstance(properties);
        } finally {
            if (suppliedDebug) { properties.put("mail.debug", debug); }
            else { properties.remove("mail.debug"); }
        }
    }
}
