package org.simplejavamail.api.mailer;

import lombok.Builder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.internal.util.SmtpDiagnosticText;

import java.io.Serializable;
import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * Find out which addresses the relay accepted during a diagnostic exchange. A relay can allow login
 * and still refuse the sender or a particular recipient. A positive reply here says nothing about a
 * later upload or delivery. Use {@link MailSubmissionReceipt} to inspect an actual send.
 * <p>
 * Provider adapters supply the findings through {@code SmtpRecipientProbeReport.builder()}. Applications should protect the
 * mailbox addresses they read through the getters. Automatic output shows up to 64 recipients by their original
 * position, giving priority to refusals and incomplete checks. Use {@link #getRecipientResults()} for the full list.
 */
public final class SmtpRecipientProbeReport implements Serializable {
    private static final long serialVersionUID = 1L;
    private static final int DISPLAY_LIMIT = 64;
    private final SmtpConnectionReport connectionReport;
    private final String envelopeSender;
    private final SmtpServerResponse senderResponse;
    private final List<RecipientResult> recipientResults;
    private final SmtpServerResponse resetResponse;
    private final String failureDescription;
    private final boolean interrupted;

    @Builder(toBuilder = true)
    private SmtpRecipientProbeReport(final SmtpConnectionReport connectionReport, final String envelopeSender,
            final SmtpServerResponse senderResponse, final List<RecipientResult> recipientResults,
            final SmtpServerResponse resetResponse, final String failureDescription, final boolean interrupted) {
        this.connectionReport = requireNonNull(connectionReport, "connectionReport");
        this.envelopeSender = envelopeSender;
        this.senderResponse = replyCodes(senderResponse);
        this.recipientResults = List.copyOf(recipientResults);
        this.resetResponse = replyCodes(resetResponse);
        this.interrupted = interrupted;
        this.failureDescription = failureDescription == null ? null : SmtpDiagnosticText.display(failureDescription);
    }

    /** A relay can echo a mailbox in any reply. Keep the same safe snapshot for every provider. */
    @Nullable
    private static SmtpServerResponse replyCodes(@Nullable final SmtpServerResponse reply) {
        if (reply == null || reply.getResponse() == null) {
            return reply;
        }
        final int code = reply.getReturnCode();
        final String codes = reply.getEnhancedStatusCode().map(status -> code + " " + status).orElse(null);
        return new SmtpServerResponse(code, codes);
    }

    /**
     * Check provider support here even if a draft error stopped the probe before it could connect.
     * Once the exchange begins, this also records connection setup, authentication and cleanup.
     */
    @NotNull public SmtpConnectionReport getConnectionReport() { return connectionReport; }

    /** The sender the provider reported for MAIL FROM, or null if the check stopped earlier or the provider supplied no evidence. */
    @Nullable public String getEnvelopeSender() { return envelopeSender; }

    /** The reply to MAIL FROM, when received. */
    @NotNull public Optional<SmtpServerResponse> getSenderResponse() { return Optional.ofNullable(senderResponse); }

    /**
     * Each occurrence in delivery order, including unattempted addresses and unanswered commands.
     * If a provider adds, omits or reorders addresses, results from the first ambiguous position
     * onward are {@link SmtpRecipientStatus#UNKNOWN}. For example, if you check the same mailbox
     * twice in a row and receive only one result for it, either occurrence could have received that reply.
     * If the provider fails without returning a report, every result is unknown. A check that stops
     * before handing the addresses to the provider leaves them {@link SmtpRecipientStatus#NOT_ATTEMPTED}.
     */
    @NotNull public List<RecipientResult> getRecipientResults() { return recipientResults; }

    /** The reply to RSET, when received. */
    @NotNull public Optional<SmtpServerResponse> getResetResponse() { return Optional.ofNullable(resetResponse); }

    /**
     * Why the check stopped, when known. If a draft error prevented the check, fix that error first.
     * The {@link #getConnectionReport() connection report} may also explain a provider limitation.
     * Individual refusals have their own results.
     */
    @Nullable public String getFailureDescription() {
        return failureDescription != null ? failureDescription : connectionReport.getFailureDescription();
    }

    /**
     * Was the thread interrupted during this recipient check? You can still inspect the replies
     * that arrived before the check stopped. Even a {@link #isComplete() complete list} can be
     * followed by an interruption during reset or cleanup.
     * <p>
     * This includes an interrupted connection attempt. If login succeeded before the check
     * stopped, {@link #getConnectionReport()} can still show a successful connection.
     */
    public boolean isInterrupted() {
        return interrupted || connectionReport.isInterrupted();
    }

    /** True if every recipient received a conclusive answer, including refusals. */
    public boolean isComplete() {
        return !recipientResults.isEmpty() && recipientResults.stream().allMatch(RecipientResult::hasAnswer);
    }

    /** True if every address received a positive RCPT reply, even if cleanup failed later. */
    public boolean areAllRecipientsAccepted() {
        return !recipientResults.isEmpty() && recipientResults.stream().allMatch(r -> r.getRcptStatus() == SmtpRecipientStatus.ACCEPTED);
    }

    /**
     * Did the entire check succeed without interruption? This includes any requested login, confirmation of the sender,
     * acceptance of every recipient, reset and cleanup. If you specified a return address, the
     * provider must confirm that it tested that address.
     */
    public boolean isSuccessful() {
        return !interrupted && connectionReport.isSuccessful() && failureDescription == null
                && envelopeSender != null && !envelopeSender.isBlank()
                && senderResponse != null && senderResponse.isPositiveCompletionReply() && areAllRecipientsAccepted()
                && resetResponse != null && resetResponse.isPositiveCompletionReply();
    }

    @Override
    public String toString() {
        final StringBuilder output = new StringBuilder("SMTP recipient probe: ")
                .append(isSuccessful() ? "SUCCESS" : connectionReport.isSupported() ? "FAILED" : "UNSUPPORTED")
                .append("\nConnected: ").append(connectionReport.isConnected())
                .append("\nTLS: ").append(connectionReport.isTlsActive())
                .append("\nAuthenticated: ").append(connectionReport.isAuthenticated())
                .append("\nSender: ").append(code(senderResponse));
        appendRecipientReplies(output);
        output.append("\nReset: ").append(code(resetResponse));
        if (getFailureDescription() != null) {
            output.append("\nProblem: ").append(getFailureDescription());
        }
        connectionReport.getTlsDetails().ifPresent(tls -> output.append("\nTLS details: ").append(tls));
        if (connectionReport.getFailurePhase() != null) {
            output.append("\nConnection failure at ").append(connectionReport.getFailurePhase());
        }
        return output.toString();
    }

    private void appendRecipientReplies(final StringBuilder output) {
        // Keep the original positions and order even if the only refusal follows 64 successful replies.
        int acceptedSlots = remainingSpaceForAcceptedReplies();
        int shown = 0;
        for (int i = 0; i < recipientResults.size() && shown < DISPLAY_LIMIT; i++) {
            final RecipientResult entry = recipientResults.get(i);
            if (entry.getRcptStatus() == SmtpRecipientStatus.ACCEPTED) {
                if (acceptedSlots == 0) {
                    continue;
                }
                acceptedSlots--;
            }
            output.append("\nRecipient #").append(i + 1).append(": ").append(entry.getRcptStatus())
                    .append(' ').append(code(entry.response));
            shown++;
        }
        if (shown < recipientResults.size()) {
            output.append("\nRecipients omitted: ").append(recipientResults.size() - shown);
        }
    }

    private int remainingSpaceForAcceptedReplies() {
        if (recipientResults.size() <= DISPLAY_LIMIT) {
            return DISPLAY_LIMIT;
        }
        final long unaccepted = recipientResults.stream()
                .filter(recipient -> recipient.getRcptStatus() != SmtpRecipientStatus.ACCEPTED)
                .limit(DISPLAY_LIMIT)
                .count();
        return DISPLAY_LIMIT - (int) unaccepted;
    }

    private static String code(final SmtpServerResponse response) {
        if (response == null) {
            return "no reply";
        }
        return response.getReturnCode() + response.getEnhancedStatusCode().map(status -> " " + status).orElse("");
    }

    /** The response to one RCPT command. A repeated address can have several different replies. */
    public static final class RecipientResult implements Serializable {
        private static final long serialVersionUID = 1L;
        private final String envelopeAddress;
        private final boolean attempted;
        private final SmtpServerResponse response;

        /** Provider adapters record whether the command was issued even when its reply was lost. */
        public RecipientResult(@NotNull final String envelopeAddress, final boolean attempted,
                @Nullable final SmtpServerResponse response) {
            this.envelopeAddress = requireNonNull(envelopeAddress, "envelopeAddress");
            this.attempted = attempted;
            this.response = replyCodes(response);
            if (!attempted && response != null) {
                throw new IllegalArgumentException("Only an attempted RCPT command can have a reply.");
            }
        }

        /** The mailbox checked, including hidden recipients. */
        @NotNull public String getEnvelopeAddress() { return envelopeAddress; }

        /** The observed reply, when available. */
        @NotNull public Optional<SmtpServerResponse> getRcptResponse() { return Optional.ofNullable(response); }

        /** A command without a conclusive reply is unknown. A skipped command is unattempted. */
        @NotNull public SmtpRecipientStatus getRcptStatus() {
            return SmtpRecipientStatus.fromReply(attempted, response);
        }

        private boolean hasAnswer() {
            final SmtpRecipientStatus status = getRcptStatus();
            return status != SmtpRecipientStatus.NOT_ATTEMPTED && status != SmtpRecipientStatus.UNKNOWN;
        }
    }
}
