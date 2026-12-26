package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static java.util.Objects.requireNonNull;

/** Both views follow one completion. A retained handle only needs the snapshot, never the attempt or Mailer. */
@ApiStatus.Internal
public final class MailSubmissionImpl extends MailSubmission {
    private final Snapshot snapshot;

    public MailSubmissionImpl(final CompletionStage<MailSubmissionReceipt> completion, final Runnable cancellationRequest,
            final Snapshot snapshot) {
        super(completion, cancellationRequest);
        this.snapshot = requireNonNull(snapshot, "snapshot");
    }

    /** @see MailSubmission#getOutcome() */
    @Override
    @NotNull
    public CompletableFuture<MailSendOutcome> getOutcome() {
        final CompletableFuture<MailSendOutcome> view = new CompletableFuture<>();
        getCompletion().whenComplete((receipt, failure) -> snapshot.publishTo(view, failure));
        return view;
    }

    /**
     * One writer freezes these facts before completing the operation. The completion publishes them
     * to all readers, including a continuation that asks for another view on the same thread.
     */
    @ApiStatus.Internal
    public static final class Snapshot {
        @Nullable private MailSendOutcome outcome;

        public void record(final MailSendOutcome outcome) {
            this.outcome = requireNonNull(outcome, "outcome");
        }

        private void publishTo(final CompletableFuture<MailSendOutcome> view, @Nullable final Throwable sendFailure) {
            if (outcome != null) {
                view.complete(outcome);
            } else if (sendFailure != null) {
                // A failed observation-ID supplier leaves no attempt to describe.
                view.completeExceptionally(sendFailure);
            } else {
                view.completeExceptionally(new IllegalStateException("The send completed without recording its outcome. Check getCompletion() for the receipt."));
            }
        }
    }
}
