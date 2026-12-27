package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Follow one asynchronous email from submission to its final result. Use {@link #getCompletion()} when you
 * want the receipt on success and the original exception on failure. Use {@link #getOutcome()} when you
 * want to record what happened to a particular job, including a failed send.
 *
 * @see Mailer.Async#sendMail
 * @see AdmissionGrant#sendMail
 */
public abstract class MailSubmission extends MailSend<MailSubmissionReceipt> {

    /** @hidden */
    @ApiStatus.Internal
    protected MailSubmission(@NotNull final CompletionStage<MailSubmissionReceipt> completion, @NotNull final Runnable cancellationRequest) {
        super(completion, cancellationRequest);
    }

    /**
     * Record the result of one job, including any receipt and failure.
     * For example, a help desk can keep the receipt for a partially accepted reply even
     * when {@link #getCompletion()} fails. This works without a result observer.
     * <pre>{@code
     * var send = grant.sendMail(replies.prepare(job));
     * var recorded = send.getOutcome()
     *     .thenAcceptAsync(outcome -> outbox.record(job.id(), job.claimToken(), outcome), storageWorkers);
     * recorded.exceptionally(failure -> {
     *     log.warn("Reconcile the unfinished claim for job {}", job.id());
     *     return null;
     * });
     * }</pre>
     * A failed send still gives you an outcome with {@link MailSendOutcome#isSuccessful()} set
     * to {@code false}. A failure creating the observation ID prevents the send from starting
     * and fails both futures. If saving the result fails, the original outcome remains available.
     * Keep the warning quick because it can run on a sending thread.
     * <p>
     * A result observer receives the same outcome, including any diagnostics. Both futures become
     * available after the inline observer returns or the Mailer tries to submit its notification.
     * Missing timings or a rejected notification leave the receipt and failure intact.
     * <p>
     * Inside the callback, use {@link MailSendOutcome#getSubmissionReceipt()} directly.
     * Waiting for another future from this send can prevent it from completing.
     *
     * @return a fresh future for this result. Completing, cancelling or timing it out affects only your copy.
     * @see MailSendOutcome#isSuccessfulAndFullyAccepted()
     * @see #requestCancellation()
     * @see <a href="https://www.simplejavamail.org/integration-toolbox.html#section-track-claim">Recording a claimed job</a>
     */
    @NotNull public abstract CompletableFuture<MailSendOutcome> getOutcome();
}
