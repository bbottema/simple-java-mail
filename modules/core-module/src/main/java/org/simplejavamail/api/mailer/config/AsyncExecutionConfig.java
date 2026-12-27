package org.simplejavamail.api.mailer.config;

import lombok.Value;
import lombok.ToString;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.util.DurationMillis;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import static java.util.Objects.requireNonNull;

/**
 * Choose how many emails your Mailer can work on and how many can wait. Unset options use
 * the factory settings. You can also supply your own executor in Java and manage it yourself.
 * <p>
 * Building or inspecting these immutable choices starts no workers, opens no connections and
 * reads no configuration sources. Setting this group again replaces your earlier choices.
 */
@Value
public class AsyncExecutionConfig {
    @Nullable Integer threadPoolSize;
    @Nullable Duration keepAliveTime;
    @Nullable Integer queueCapacity;
    @Nullable @ToString.Exclude ExecutorService executorService;
    boolean executorServiceCleared;
    @Nullable Boolean rejectWhenFull;
    @Nullable Duration capacityWait;

    private AsyncExecutionConfig(final Builder builder) {
        threadPoolSize = builder.threadPoolSize;
        keepAliveTime = builder.keepAliveTime;
        DurationMillis.toNullableInt(keepAliveTime, "keepAliveTime");
        queueCapacity = builder.queueCapacity;
        executorService = builder.executorService;
        executorServiceCleared = builder.executorServiceCleared;
        rejectWhenFull = builder.rejectWhenFull;
        capacityWait = builder.capacityWait;
    }

    /** @return A builder containing no supplied choices. */
    @NotNull public static Builder builder() { return new Builder(); }
    /** @return An independent builder retaining supplied choices and borrowed-resource identities. */
    @NotNull public Builder toBuilder() { return new Builder(this); }
    /** @see Builder#withThreadPoolSize(Integer) */
    @Nullable public Integer getThreadPoolSize() { return threadPoolSize; }
    /** @see Builder#withKeepAliveTime(Duration) */
    @Nullable public Duration getKeepAliveTime() { return keepAliveTime; }
    /** @see Builder#withQueueCapacity(int) */
    @Nullable public Integer getQueueCapacity() { return queueCapacity; }
    /**
     * @return The supplied, borrowed executor itself, or {@code null} when no executor is supplied; inspection never creates an executor.
     * @see Builder#withExecutorService(ExecutorService)
     */
    @Nullable public ExecutorService getExecutorService() { return executorService; }
    /**
     * Whether this group explicitly cleared its Java-only executor registration.
     * @see Builder#clearExecutorService()
     */
    public boolean isExecutorServiceCleared() { return executorServiceCleared; }
    /**
     * True for immediate rejection, false for a bounded wait, null for captured configuration.
     * @see Builder#rejectWhenFull()
     */
    @Nullable public Boolean getRejectWhenFull() { return rejectWhenFull; }
    /**
     * Supplied admission wait, ignored for immediate rejection; null inherits the captured wait.
     * @see Builder#waitForCapacity(Duration)
     */
    @Nullable public Duration getCapacityWait() { return capacityWait; }

    /** Explicit choices for this group; inspection does not build or validate an incomplete configuration. */
    public static final class Builder {
        private Integer threadPoolSize;
        private Duration keepAliveTime;
        private Integer queueCapacity;
        private ExecutorService executorService;
        private boolean executorServiceCleared;
        private Boolean rejectWhenFull;
        private Duration capacityWait;
        private Builder() { }
        private Builder(final AsyncExecutionConfig config) {
            threadPoolSize = config.threadPoolSize;
            keepAliveTime = config.keepAliveTime;
            queueCapacity = config.queueCapacity;
            executorService = config.executorService;
            executorServiceCleared = config.executorServiceCleared;
            rejectWhenFull = config.rejectWhenFull;
            capacityWait = config.capacityWait;
        }
        /**
         * Choose how many emails the built-in executor can work on at once. Its workers can serve many callers, so
         * they start without inheriting the submitting thread's local values. Pass job-specific data explicitly.
         * The workers use the context class loader present when the Mailer was built to find mail providers.
         * When unspecified, the count is one without the batch module or {@value org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_POOL_SIZE} with it.
         *
         * @param threadPoolSize number of workers, at least one
         *
         * @see #resetThreadPoolSize()
         * @see #withExecutorService(ExecutorService)
         */
        @NotNull public Builder withThreadPoolSize(final Integer threadPoolSize) { this.threadPoolSize = requireNonNull(threadPoolSize, "threadPoolSize"); return this; }
        /** @see #withThreadPoolSize(Integer) */
        @Nullable public Integer getThreadPoolSize() { return threadPoolSize; }
        /**
         * Selects the published worker-count fallback, including when the batch module is absent.
         * @see #withThreadPoolSize(Integer)
         */
        @NotNull public Builder resetThreadPoolSize() { return withThreadPoolSize(MailerGenericBuilder.DEFAULT_POOL_SIZE); }
        /**
         * Restores captured configuration for this member.
         * @see #withThreadPoolSize(Integer)
         */
        @NotNull public Builder useConfiguredThreadPoolSize() { threadPoolSize = null; return this; }
        /**
         * Sets how long idle built-in executor workers remain alive. A positive duration permits core workers to time out,
         * allowing the JVM to exit after their work finishes. Zero keeps core workers alive until the Mailer is closed.
         * Explicit Java and property values are honored independently of the batch module and of the worker-count choice.
         * When unspecified, keep-alive is zero without the batch module or {@link org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_POOL_KEEP_ALIVE_TIME} with it.
         *
         * @param keepAliveTime Nonnegative duration, exactly representable as integer milliseconds.
         * @throws IllegalArgumentException If the duration has fractional milliseconds or exceeds the integer-millisecond range.
         *
         * @see #resetKeepAliveTime()
         */
        @NotNull public Builder withKeepAliveTime(final Duration keepAliveTime) { DurationMillis.toNullableInt(keepAliveTime, "keepAliveTime"); this.keepAliveTime = requireNonNull(keepAliveTime, "keepAliveTime"); return this; }
        /** @see #withKeepAliveTime(Duration) */
        @Nullable public Duration getKeepAliveTime() { return keepAliveTime; }
        /**
         * Selects the published worker keep-alive fallback, including when the batch module is absent.
         * @see #withKeepAliveTime(Duration)
         */
        @NotNull public Builder resetKeepAliveTime() { return withKeepAliveTime(MailerGenericBuilder.DEFAULT_POOL_KEEP_ALIVE_TIME); }
        /**
         * Restores captured configuration for this member.
         * @see #withKeepAliveTime(Duration)
         */
        @NotNull public Builder useConfiguredKeepAliveTime() { keepAliveTime = null; return this; }
        /**
         * Limit how many jobs can wait for a worker. For example, with two workers and a queue of
         * twenty, you can have two invoices in progress and twenty more waiting.
         * <p>
         * Use {@code 0} to accept work only when a worker is available, a positive number to allow
         * that many waiting jobs, or {@code -1} for the default unbounded queue. With a finite queue,
         * choose {@link #rejectWhenFull()} (the default) or {@link #waitForCapacity(Duration)}.
         * The Mailer takes waiting jobs in order, but several workers can finish out of order.
         * <p>
         * Each async send, simple batch or async connection check takes one place. A batch reads its
         * emails one at a time. Synchronous sends and the standalone batch executor use no places here.
         * The limit controls waiting jobs, independently of connection count or attachment sizes.
         * The Mailer selects the destination and prepares the email once work starts.
         * <p>
         * These settings apply to the built-in executor. If you {@link #withExecutorService(ExecutorService)
         * supply an executor}, configure its queue directly.
         *
         * @param queueCapacity maximum waiting jobs, or {@code -1} for no limit
         * @throws IllegalArgumentException if the capacity is below {@code -1}
         * @see #useConfiguredCapacityPolicy()
         * @see Mailer#getAsyncQueueSnapshot()
         */
        @NotNull public Builder withQueueCapacity(final int queueCapacity) {
            if (queueCapacity < -1) {
                throw new IllegalArgumentException("Async queue capacity must be -1 for an unbounded queue, zero for direct handoff, or a positive limit.");
            }
            this.queueCapacity = requireNonNull(queueCapacity, "queueCapacity");
            return this;
        }
        /** @see #withQueueCapacity(int) */
        @Nullable public Integer getQueueCapacity() { return queueCapacity; }
        /**
         * Selects the published library fallback.
         * @see #withQueueCapacity(int)
         */
        @NotNull public Builder resetQueueCapacity() { return withQueueCapacity(MailerGenericBuilder.DEFAULT_ASYNC_QUEUE_CAPACITY); }
        /**
         * Restores captured configuration for this member.
         * @see #withQueueCapacity(int)
         */
        @NotNull public Builder useConfiguredQueueCapacity() { queueCapacity = null; return this; }
        /**
         * Use this when your application already manages a pool of threads for sending mail.
         * Keep it running until the Mailer closes, then shut it down yourself.
         * <p>
         * Choose an executor that runs every accepted task and throws
         * {@link java.util.concurrent.RejectedExecutionException} when full. A silently dropped task
         * can leave the Mailer waiting forever during shutdown. Use {@link #resetQueue()} to remove
         * any non-default built-in queue settings before supplying your own executor.
         * <p>
         * By default the Mailer starts its own named, non-daemon workers as needed with an unbounded queue.
         * You can set the {@link #withThreadPoolSize(Integer) worker count},
         * {@link #withKeepAliveTime(Duration) idle time} and {@link #withQueueCapacity(int) queue limit}
         * in Java or properties, with or without the batch module.
         *
         * @param executorService your executor for asynchronous sends, batches and connection checks
         * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-mailer-lifecycle">Closing a Mailer</a>
         */
        @NotNull public Builder withExecutorService(@NotNull final ExecutorService executorService) { this.executorService = requireNonNull(executorService, "executorService"); executorServiceCleared = false; return this; }
        /**
         * @return The supplied, borrowed executor itself, or {@code null} when none is supplied; no default executor is created by inspection.
         * @see #withExecutorService(ExecutorService)
         */
        @Nullable public ExecutorService getExecutorService() { return executorService; }
        /**
         * Removes the supplied executor, restoring Mailer-owned execution with the current worker and queue settings.
         * Explicit worker choices are honored with or without the batch module. Queue settings are not reset, and a borrowed executor is never shut down.
         * @see #withExecutorService(ExecutorService)
         */
        @NotNull public Builder clearExecutorService() { executorService = null; executorServiceCleared = true; return this; }
        /**
         * Removes the supplied Java executor registration so the Mailer owns its executor; current worker and queue choices remain.
         * There is no property-backed executor registration to restore, and a borrowed executor is never shut down.
         * @see #withExecutorService(ExecutorService)
         */
        @NotNull public Builder useConfiguredExecutorService() { executorService = null; executorServiceCleared = false; return this; }
        /**
         * Turn away a new job immediately when the workers and queue are full. This is the default
         * for a finite queue and clears any wait set by {@link #waitForCapacity(Duration)}.
         * <p>
         * The send fails with {@link org.simplejavamail.api.mailer.MailSendRejectedException}
         * before using any SMTP or proxy resources. An inline result observer runs on the calling thread.
         * A rejected batch leaves its source untouched and reports no individual results.
         *
         * @see #waitForCapacity(Duration)
         */
        @NotNull public Builder rejectWhenFull() { rejectWhenFull = true; capacityWait = null; return this; }
        /**
         * Give the Mailer a little time to find room when its queue is full. For example, allow
         * {@code Duration.ofMillis(250)} for a busy worker to finish. Your thread waits without
         * doing SMTP work. Avoid this on an event loop or inside an observer that may be keeping
         * the only worker busy.
         * <p>
         * The wait counts toward the total send timeout and can end sooner if that deadline expires.
         * Interruption rejects the request and preserves the interrupt flag. A rejection is reported
         * as described by {@link #rejectWhenFull()}.
         * <p>
         * Use this with a finite built-in queue. The property default is
         * {@link MailerGenericBuilder#DEFAULT_ASYNC_QUEUE_WAIT_TIMEOUT one second}.
         * This method sets an explicit limit. Configure a supplied executor directly instead.
         *
         * @param wait positive duration in whole milliseconds within the integer range
         * @throws IllegalArgumentException if the duration is not positive or cannot be represented exactly
         * @see #rejectWhenFull()
         */
        @NotNull public Builder waitForCapacity(@NotNull final Duration wait) {
            if (DurationMillis.toInt(wait, "capacityWait") <= 0) {
                throw new IllegalArgumentException("Async queue wait timeout must be positive. Supply a duration such as Duration.ofSeconds(1).");
            }
            rejectWhenFull = false; capacityWait = wait; return this;
        }
        /**
         * Restores the captured admission policy and wait.
         * @see #waitForCapacity(Duration)
         */
        @NotNull public Builder useConfiguredCapacityPolicy() { rejectWhenFull = null; capacityWait = null; return this; }
        /**
         * Selects the published queue defaults: unbounded queuing, immediate rejection and a one-second admission wait (ignored for rejection).
         * Replaces captured capacity, policy and admission-wait choices.
         * This permits handing execution to a caller-owned executor when the factory configures a built-in queue.
         * @see #withQueueCapacity(int)
         * @see #rejectWhenFull()
         */
        @NotNull public Builder resetQueue() {
            queueCapacity = MailerGenericBuilder.DEFAULT_ASYNC_QUEUE_CAPACITY;
            rejectWhenFull = MailerGenericBuilder.DEFAULT_ASYNC_QUEUE_OVERFLOW_POLICY == AsyncQueueOverflowPolicy.REJECT;
            capacityWait = MailerGenericBuilder.DEFAULT_ASYNC_QUEUE_WAIT_TIMEOUT;
            return this;
        }
        /**
         * True for rejection, false for waiting, null for inheritance.
         * @see #rejectWhenFull()
         */
        @Nullable public Boolean getRejectWhenFull() { return rejectWhenFull; }
        /**
         * Supplied admission wait, ignored when rejection is selected.
         * @see #waitForCapacity(Duration)
         */
        @Nullable public Duration getCapacityWait() { return capacityWait; }
        /** Describes choices while hiding application-owned executor details. */
        @Override public String toString() { return "AsyncExecutionConfig.Builder"; }
        /** @return An immutable snapshot; feature validation remains with its owning runtime. */
        @NotNull public AsyncExecutionConfig build() { return new AsyncExecutionConfig(this); }
    }
}
