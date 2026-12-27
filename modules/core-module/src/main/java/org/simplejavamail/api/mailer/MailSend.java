package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/**
 * Follow an asynchronous send through {@link #getCompletion()} and request cancellation only when needed.
 * For an individual email, {@link MailSubmission#getOutcome()} also gives you the result to record against your job.
 * If you get a {@link MailSendCancelledException} or {@link MailSendTimeoutException}, check any receipt
 * before trying again. The server may have accepted the email even if you never received its final reply.
 *
 * @param <T> The completed value, normally {@link Void} or {@link MailSubmissionReceipt}.
 */
public class MailSend<T> {

    private final CompletableFuture<T> completion = new CompletableFuture<>();
    private final AtomicReference<Runnable> cancellationRequest;

    /**
     * Creates a handle for a Mailer implementation. The producer owns the supplied completion stage and must complete it only after
     * operation exit, required cleanup, and the configured observer ordering. The cancellation action must request stopping that work,
     * not merely cancel its future; it must tolerate the race with operation completion and must not invoke application observers.
     */
    public MailSend(@NotNull final CompletionStage<T> completion, @NotNull final Runnable cancellationRequest) {
        this.cancellationRequest = new AtomicReference<>(requireNonNull(cancellationRequest, "cancellationRequest"));
        requireNonNull(completion, "completion").whenComplete((value, failure) -> {
            // Callers can keep the result indefinitely. Release the operation before running their continuations.
            this.cancellationRequest.set(null);
            if (failure == null) {
                this.completion.complete(value);
            } else {
                this.completion.completeExceptionally(failure);
            }
        });
    }

    /**
     * Use this future to wait for success or handle a send failure as an exception.
     * For one email, {@code getCompletion().get()} waits for the receipt. For a batch,
     * it waits for the whole batch to finish. To record a receipt and a failure together,
     * use {@link MailSubmission#getOutcome()} on an individual send.
     * <p>
     * Each call gives you a fresh future with the same result or failure. Completing, cancelling
     * or timing out that future affects only your copy. Use {@link #requestCancellation()} to
     * ask the Mailer to stop this send.
     * <p>
     * Inline result observers finish before completion. If you supply an observer executor,
     * the Mailer first tries to submit the callback. Your application waits for any later work.
     * Use {@link CompletableFuture#thenCombine thenCombine} when you need two results. Waiting for
     * a second future inside the first one's callback can prevent the second from completing.
     */
    @NotNull
    public final CompletableFuture<T> getCompletion() {
        final CompletableFuture<T> view = new CompletableFuture<>();
        completion.whenComplete((value, failure) -> {
            if (failure == null) {
                view.complete(value);
            } else {
                view.completeExceptionally(failure);
            }
        });
        return view;
    }

    /**
     * Ask the Mailer to stop any remaining work. Repeating the request or making it after completion
     * has no effect. Supported transports can interrupt network I/O. Other providers and your own
     * callbacks may need to finish what they're doing first.
     * <p>
     * Check {@link #getCompletion()} and any receipt before sending again. The server may already
     * have accepted the email.
     */
    public final void requestCancellation() {
        final Runnable request = cancellationRequest.getAndSet(null);
        if (request != null) {
            request.run();
        }
    }
}
