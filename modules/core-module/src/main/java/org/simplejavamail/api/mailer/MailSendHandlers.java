package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.Executor;

import static java.util.Objects.requireNonNull;

/**
 * Choose how to follow a send and where to record its result. Apply the same choices
 * to every email or create a group for one job. Your application owns the callbacks
 * and any executors you supply.
 *
 * @see MailerGenericBuilder#withSendHandlers(MailSendHandlers)
 * @see MailerGenericBuilder#withSendHandlersFactory(java.util.function.Function)
 */
public final class MailSendHandlers {

	@Nullable private final MailSendResultObserver resultObserver;
	@Nullable private final Executor resultObserverExecutor;
	@Nullable private final MailSendProgressObserver progressObserver;
	@Nullable private final Executor progressObserverExecutor;

	private MailSendHandlers(final Builder builder) {
		resultObserver = builder.resultObserver;
		resultObserverExecutor = builder.resultObserverExecutor;
		progressObserver = builder.progressObserver;
		progressObserverExecutor = builder.progressObserverExecutor;
	}

	/** Starts with neither observer configured. */
	@NotNull public static Builder builder() { return new Builder(); }
	/** Returns an independent builder retaining these borrowed callbacks and executors. */
	@NotNull public Builder toBuilder() { return new Builder(this); }
	/** @see Builder#withResultObserver(MailSendResultObserver) */
	@Nullable public MailSendResultObserver getResultObserver() { return resultObserver; }
	/** @see Builder#withResultObserver(MailSendResultObserver, Executor) */
	@Nullable public Executor getResultObserverExecutor() { return resultObserverExecutor; }
	/** @see Builder#withProgressObserver(MailSendProgressObserver) */
	@Nullable public MailSendProgressObserver getProgressObserver() { return progressObserver; }
	/** @see Builder#withProgressObserver(MailSendProgressObserver, Executor) */
	@Nullable public Executor getProgressObserverExecutor() { return progressObserverExecutor; }

	/** Mutable choices copied into each built handler group. */
	public static final class Builder {
		@Nullable private MailSendResultObserver resultObserver;
		@Nullable private Executor resultObserverExecutor;
		@Nullable private MailSendProgressObserver progressObserver;
		@Nullable private Executor progressObserverExecutor;

		private Builder() { }
		private Builder(final MailSendHandlers handlers) {
			resultObserver = handlers.resultObserver;
			resultObserverExecutor = handlers.resultObserverExecutor;
			progressObserver = handlers.progressObserver;
			progressObserverExecutor = handlers.progressObserverExecutor;
		}

		/**
		 * Run a quick action, such as updating a counter, before the send completes.
		 * Different sends can call you concurrently. The Mailer logs and ignores runtime
		 * exceptions from the observer. This replaces any previous result observer and
		 * runs the new one on the thread completing the send.
		 *
		 * @param observer thread-safe callback for the final outcome
		 * @return this builder
		 */
		@NotNull public Builder withResultObserver(@NotNull final MailSendResultObserver observer) {
			resultObserver = requireNonNull(observer, "resultObserver"); resultObserverExecutor = null; return this;
		}
		/**
		 * Use your own executor for slower work such as saving receipts. The Mailer submits the
		 * notification before completing the send. It doesn't wait for a queued callback to finish,
		 * so allow time for those writes before shutting down your executor.
		 * <p>
		 * Callbacks may run concurrently. An executor that blocks or runs callbacks immediately
		 * can delay the send. If it rejects a notification, the Mailer logs the rejection and
		 * drops that notification.
		 *
		 * @param observer thread-safe callback for the final outcome
		 * @param executor the executor your application manages
		 * @return this builder
		 * @see #withResultObserver(MailSendResultObserver)
		 */
		@NotNull public Builder withResultObserver(@NotNull final MailSendResultObserver observer, @NotNull final Executor executor) {
			requireNonNull(observer, "resultObserver"); requireNonNull(executor, "resultObserverExecutor");
			resultObserver = observer; resultObserverExecutor = executor; return this;
		}
		/**
		 * Removes the result callback and its executor only.
		 * @see #withResultObserver(MailSendResultObserver)
		 */
		@NotNull public Builder clearResultObserver() { resultObserver = null; resultObserverExecutor = null; return this; }
		/**
		 * Follow a send while it's running. For example, show how much of a large email
		 * has been uploaded. This replaces the previous progress observer and runs callbacks
		 * one at a time on a separate daemon thread. A slow callback can delay other updates.
		 * <p>
		 * The Mailer keeps the latest pending update for up to 1,024 sends alongside the current
		 * callback. It drops the oldest pending update when full. Upload counts normally update
		 * at most once every 250 milliseconds. Stage changes and the final count can arrive sooner.
		 * Ignore late updates once you have the final result.
		 * <p>
		 * Runtime exceptions from the observer are logged and ignored. Closing the Mailer drops
		 * pending updates and lets a running callback finish without waiting for it.
		 *
		 * @param observer callback for the latest progress
		 * @return this builder
		 */
		@NotNull public Builder withProgressObserver(@NotNull final MailSendProgressObserver observer) {
			progressObserver = requireNonNull(observer, "progressObserver"); progressObserverExecutor = null; return this;
		}
		/**
		 * Use your executor for progress callbacks. The same
		 * {@link #withProgressObserver(MailSendProgressObserver) limits and ordering} apply.
		 * The Mailer calls your executor from its progress thread. Even if your executor runs
		 * the task immediately, the sending thread stays free. Rejected updates are logged and dropped.
		 *
		 * @param observer callback for the latest progress
		 * @param executor an executor you manage, preferably separate from your send workers
		 * @return this builder
		 */
		@NotNull public Builder withProgressObserver(@NotNull final MailSendProgressObserver observer, @NotNull final Executor executor) {
			requireNonNull(observer, "progressObserver"); requireNonNull(executor, "progressObserverExecutor");
			progressObserver = observer; progressObserverExecutor = executor; return this;
		}
		/**
		 * Removes the progress callback and its executor only.
		 * @see #withProgressObserver(MailSendProgressObserver)
		 */
		@NotNull public Builder clearProgressObserver() { progressObserver = null; progressObserverExecutor = null; return this; }
		/** @see #withResultObserver(MailSendResultObserver) */
		@Nullable public MailSendResultObserver getResultObserver() { return resultObserver; }
		/** @see #withResultObserver(MailSendResultObserver, Executor) */
		@Nullable public Executor getResultObserverExecutor() { return resultObserverExecutor; }
		/** @see #withProgressObserver(MailSendProgressObserver) */
		@Nullable public MailSendProgressObserver getProgressObserver() { return progressObserver; }
		/** @see #withProgressObserver(MailSendProgressObserver, Executor) */
		@Nullable public Executor getProgressObserverExecutor() { return progressObserverExecutor; }
		/** Captures these choices without allocating threads or taking ownership of application resources. */
		@NotNull public MailSendHandlers build() { return new MailSendHandlers(this); }
	}
}
