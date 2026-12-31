package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport.RecipientResult;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter.Connector;

import java.util.ArrayList;
import java.util.List;

/** One diagnostic transaction. Never enter Angus's message submission loop, even when PIPELINING is enabled. */
final class AngusRecipientProbe {
    private final AngusProbeTransport transport;
    private final SmtpDeliveryEnvelope envelope;
    private final boolean legacySmtpContentSupport;
    private final List<RecipientResult> recipients = new ArrayList<>();
    private String sender;
    private SmtpServerResponse senderReply;
    private SmtpServerResponse resetReply;
    private String problem;
    private boolean canReset;

    AngusRecipientProbe(final AngusProbeTransport transport, final SmtpDeliveryEnvelope envelope, final boolean legacySmtpContentSupport) {
        this.transport = transport;
        this.envelope = envelope;
        this.legacySmtpContentSupport = legacySmtpContentSupport;
        for (Recipient recipient : envelope.getRecipients()) {
            recipients.add(new RecipientResult(recipient.getAddress(), false, null));
        }
    }

    SmtpRecipientProbeReport check(final Session session, @Nullable final String from, final Connector connector) {
        try {
            transport.connectForProbe(connector);
            if (!transport.observeInterruption() && transport.report().isSuccessful()) {
                checkEnvelope(session, from);
            }
        } catch (MessagingException | RuntimeException failure) {
            transport.recordFailure(failure);
        } finally {
            transport.observeInterruption();
            try {
                resetTransaction();
            } finally {
                transport.closeProbe();
            }
        }
        // A blocking RSET or QUIT can return normally with the interrupt flag set.
        // Keep all replies and any earlier failure, even when both cleanup commands succeeded.
        if (transport.observeInterruption()) {
            problem = problem == null ? "The recipient check was interrupted." : problem + " The check was also interrupted.";
        }
        return SmtpRecipientProbeReport.builder()
                .connectionReport(transport.report())
                .envelopeSender(sender)
                .senderResponse(senderReply)
                .recipientResults(recipients)
                .resetResponse(resetReply)
                .failureDescription(problem)
                .build();
    }

    private void checkEnvelope(final Session session, @Nullable final String from) {
        try {
            final ProbeEnvelopeCommands commands = new ProbeEnvelopeCommands(session, transport, envelope, from, legacySmtpContentSupport);
            if (transport.observeInterruption()) {
                return;
            }
            sender = commands.sender();
            senderReply = command(commands.mailFrom());
            // Angus expects exactly 250 here, even though several positive codes are valid for RCPT.
            if (senderReply == null || senderReply.getReturnCode() != 250) {
                problem = senderReply == null ? "The relay did not answer MAIL FROM." : "The relay did not confirm MAIL FROM with 250.";
                return;
            }
            canReset = true;
            checkRecipients(commands);
        } catch (ProbeEnvelopeCommands.Unavailable unavailable) {
            problem = unavailable.getMessage();
        } catch (MessagingException | RuntimeException failure) {
            // The command might already be on the wire. A further command could consume the missing reply.
            canReset = false;
            problem = "The SMTP exchange stopped before the relay answered. Check the connection and provider timeouts.";
        }
    }

    private void checkRecipients(final ProbeEnvelopeCommands commands) throws MessagingException {
        for (int index = 0; index < recipients.size(); index++) {
            if (transport.observeInterruption()) {
                return;
            }
            final String address = recipients.get(index).getEnvelopeAddress();
            final String command = commands.rcptTo(index);
            recipients.set(index, new RecipientResult(address, true, null));
            final SmtpServerResponse response = command(command);
            recipients.set(index, new RecipientResult(address, true, response));
            // A continuation is inconclusive. The relay could interpret another command as input for this one.
            if (response == null || response.getReturnCode() == 421 || response.getReturnCode() / 100 == 3) {
                canReset = false;
                problem = "The relay stopped the recipient exchange. Inspect the available replies.";
                return;
            }
        }
    }

    private void resetTransaction() {
        if (!canReset) {
            return;
        }
        try {
            resetReply = command("RSET");
        } catch (MessagingException | RuntimeException ignored) {
            // Preserve all completed replies even if reset failed.
        }
        if (resetReply == null || resetReply.getReturnCode() != 250) {
            problem = problem == null ? "The relay did not confirm RSET." : problem + " Reset also failed.";
        }
    }

    /** The report strips reply text, including any mailbox echoed by the server. */
    @Nullable
    private SmtpServerResponse command(final String command) throws MessagingException {
        final int code;
        try {
            code = transport.simpleCommand(command);
        } finally {
            transport.observeInterruption();
        }
        if (code < 200 || code >= 600) {
            return null;
        }
        return new SmtpServerResponse(code, transport.getLastServerResponse());
    }
}
