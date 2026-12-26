package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.PullResult;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

/** Each registration takes an independent copy of the callback and execution settings. */
final class CapacityListenerBuilderImpl implements CapacityListenerBuilder {
    private final CapacityDispatcher dispatcher;
    @Nullable private Runnable onAsyncCapacity;
    @Nullable private Runnable onPoolCapacity;
    @Nullable private Function<AdmissionGrant, PullResult> onAdmissionGranted;
    @Nullable private Function<AdmissionGrant, PullResult> onAdmissionGrantedWhenPoolHasRoom;
    private int parallelism = MailerGenericBuilder.DEFAULT_CAPACITY_LISTENER_PARALLELISM;
    @Nullable private Executor executor;
    @Nullable private Duration grantExpiry;

    CapacityListenerBuilderImpl(final CapacityDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /** @see CapacityListenerBuilder#register() */
    @Override
    public CapacityRegistration register() {
        return dispatcher.register(this, false);
    }

    /** @see CapacityListenerBuilder#registerPaused() */
    @Override
    public CapacityRegistration registerPaused() {
        return dispatcher.register(this, true);
    }

    /** @see CapacityListenerBuilder#onAsyncCapacity(Runnable) */
    @Override
    public CapacityListenerBuilder onAsyncCapacity(final Runnable handler) {
        onAsyncCapacity = requireNonNull(handler, "onAsyncCapacity");
        return this;
    }

    /** @see CapacityListenerBuilder#clearAsyncCapacity() */
    @Override
    public CapacityListenerBuilder clearAsyncCapacity() {
        onAsyncCapacity = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getOnAsyncCapacity() */
    @Override
    @Nullable
    public Runnable getOnAsyncCapacity() {
        return onAsyncCapacity;
    }

    /** @see CapacityListenerBuilder#onPoolCapacity(Runnable) */
    @Override
    public CapacityListenerBuilder onPoolCapacity(final Runnable handler) {
        onPoolCapacity = requireNonNull(handler, "onPoolCapacity");
        return this;
    }

    /** @see CapacityListenerBuilder#clearPoolCapacity() */
    @Override
    public CapacityListenerBuilder clearPoolCapacity() {
        onPoolCapacity = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getOnPoolCapacity() */
    @Override
    @Nullable
    public Runnable getOnPoolCapacity() {
        return onPoolCapacity;
    }

    /** @see CapacityListenerBuilder#onAdmissionGranted(Function) */
    @Override
    public CapacityListenerBuilder onAdmissionGranted(final Function<AdmissionGrant, PullResult> handler) {
        onAdmissionGranted = requireNonNull(handler, "onAdmissionGranted");
        return this;
    }

    /** @see CapacityListenerBuilder#clearAdmissionGranted() */
    @Override
    public CapacityListenerBuilder clearAdmissionGranted() {
        onAdmissionGranted = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getOnAdmissionGranted() */
    @Override
    @Nullable
    public Function<AdmissionGrant, PullResult> getOnAdmissionGranted() {
        return onAdmissionGranted;
    }

    /** @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(Function) */
    @Override
    public CapacityListenerBuilder onAdmissionGrantedWhenPoolHasRoom(final Function<AdmissionGrant, PullResult> handler) {
        onAdmissionGrantedWhenPoolHasRoom = requireNonNull(handler, "onAdmissionGrantedWhenPoolHasRoom");
        return this;
    }

    /** @see CapacityListenerBuilder#clearAdmissionGrantedWhenPoolHasRoom() */
    @Override
    public CapacityListenerBuilder clearAdmissionGrantedWhenPoolHasRoom() {
        onAdmissionGrantedWhenPoolHasRoom = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getOnAdmissionGrantedWhenPoolHasRoom() */
    @Override
    @Nullable
    public Function<AdmissionGrant, PullResult> getOnAdmissionGrantedWhenPoolHasRoom() {
        return onAdmissionGrantedWhenPoolHasRoom;
    }

    /** @see CapacityListenerBuilder#withParallelism(int) */
    @Override
    public CapacityListenerBuilder withParallelism(final int parallelism) {
        if (parallelism <= 0) {
            throw new IllegalArgumentException("Callback parallelism must be positive");
        }
        this.parallelism = parallelism;
        return this;
    }

    /** @see CapacityListenerBuilder#resetParallelism() */
    @Override
    public CapacityListenerBuilder resetParallelism() {
        parallelism = MailerGenericBuilder.DEFAULT_CAPACITY_LISTENER_PARALLELISM;
        return this;
    }

    /** @see CapacityListenerBuilder#getParallelism() */
    @Override
    public int getParallelism() {
        return parallelism;
    }

    /** @see CapacityListenerBuilder#withExecutor(Executor) */
    @Override
    public CapacityListenerBuilder withExecutor(final Executor executor) {
        this.executor = requireNonNull(executor, "executor");
        return this;
    }

    /** @see CapacityListenerBuilder#resetExecutor() */
    @Override
    public CapacityListenerBuilder resetExecutor() {
        executor = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getExecutor() */
    @Override
    @Nullable
    public Executor getExecutor() {
        return executor;
    }

    /** @see CapacityListenerBuilder#withGrantExpiry(Duration) */
    @Override
    public CapacityListenerBuilder withGrantExpiry(final Duration expiry) {
        MailSendAdmission.positiveNanos(expiry, "Grant expiry");
        grantExpiry = expiry;
        return this;
    }

    /** @see CapacityListenerBuilder#resetGrantExpiry() */
    @Override
    public CapacityListenerBuilder resetGrantExpiry() {
        grantExpiry = null;
        return this;
    }

    /** @see CapacityListenerBuilder#getGrantExpiry() */
    @Override
    @Nullable
    public Duration getGrantExpiry() {
        return grantExpiry;
    }
}
