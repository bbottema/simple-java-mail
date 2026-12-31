package testutil.execution;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Join while the launcher is still on the stack. A caller can alter its own view only. */
public final class ShutdownViews {
    private final CompletableFuture<Void> witness;
    private final CompletableFuture<Void> cancelled;
    private final CompletableFuture<Void> completed;
    private final boolean pending;

    public ShutdownViews(final Supplier<CompletableFuture<Void>> join) {
        witness = join.get();
        cancelled = join.get();
        completed = join.get();
        pending = !witness.isDone() && cancelled.cancel(false) && completed.complete(null) && !witness.isDone();
    }

    public void verifyIsolation() {
        assertThat(pending).as("independent views before launch").isTrue();
        assertThat(witness).isNotSameAs(cancelled).isNotSameAs(completed);
        assertThat(cancelled.isCancelled()).isTrue();
        assertThat(completed).isCompletedWithValue(null);
    }

    public void verifySuccess(final CompletableFuture<Void> owner) throws Exception {
        verifyIsolation();
        assertThat(owner).isNotSameAs(witness);
        owner.get(8, SECONDS);
        witness.get(8, SECONDS);
    }

    public void verifyFailure(final Throwable cause) {
        verifyIsolation();
        assertThat(catchThrowable(() -> witness.get(8, SECONDS)))
                .isInstanceOf(ExecutionException.class).hasRootCause(cause);
    }
}
