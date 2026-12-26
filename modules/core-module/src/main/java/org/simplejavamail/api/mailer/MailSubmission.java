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
     * Save the outcome of this email even if the relay accepted only some recipients or connection cleanup failed.
     * The outcome keeps the original failure and any available receipt together. Use
     * {@link MailSendOutcome#isSuccessfulAndFullyAccepted()} when your outbox requires both a clean send
     * and confirmation that the relay accepted every recipient.
     * <pre>{@code
     * var send = grant.sendMail(replies.prepare(job));
     * var recorded = send.getOutcome()
     *     .thenAcceptAsync(outcome -> outbox.record(job.id(), job.claimToken(), outcome), storageWorkers);
     * recorded.exceptionally(failure -> {
     *     log.warn("Reconcile the unfinished claim for job {}", job.id());
     *     return null;
     * });
     * }</pre>
     * A failed attempt completes this future normally with {@link MailSendOutcome#isSuccessful()} equal to
     * {@code false}. A failure creating the observation ID prevents the attempt from starting and completes
     * both views exceptionally. A rejected storage task or failed write in this example affects the
     * application's continuation. The original outcome remains available. The warning can run on a send
     * thread, so leave database recovery to a separate process.
     * <p>
     * You can use this method without registering an observer. A configured result observer receives the same
     * outcome, including diagnostics. Both views become available after inline observation or the attempt to
     * hand off to the observer's executor, even when that executor rejects the notification.
     * <p>
     * Once the send has an observation ID, this future gives you the outcome even if the Mailer
     * cannot collect a timing or a history. You can record the receipt and failure from that one
     * outcome, as in the
     * <a href="https://www.simplejavamail.org/integration-toolbox.html#section-track-claim">Integration Toolbox example</a>.
     * <p>
     * Inside an outcome callback, read {@link MailSendOutcome#getSubmissionReceipt()} directly.
     * An inline callback that waits for another future from this send can hold up its completion.
     *
     * @return A fresh future for this send. Completing, cancelling or timing out the future affects only that view.
     * @see #requestCancellation()
     * @see MailSendOutcome#getSubmissionReceipt()
     */
    @NotNull public abstract CompletableFuture<MailSendOutcome> getOutcome();
}
