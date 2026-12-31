package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * Step the real registration through one inspection at a time. The driver controls the clock,
 * shared pool answer and executor. The gate, invocation and handler decide whether anyone may enter.
 */
final class DispatchReplay implements AutoCloseable {
    private static final Duration LIFETIME = Duration.ofHours(1);
    private final AtomicLong now = new AtomicLong();
    private final AtomicLong openings = new AtomicLong();
    private final MailSendAdmission admission;
    private final MailerImpl owner;
    private final MailerImpl mailer;
    private final CapacityRegistrationImpl registration;
    private long poolChanges;
    private CapacityDispatcher.PoolAnswer shared = CapacityDispatcher.PoolAnswer.AVAILABLE;

    DispatchReplay(final int places, final BooleanSupplier check, final Executor callbacks,
                   final Function<AdmissionGrant, PullResult> read) {
        owner = (MailerImpl) SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
                .withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(places).withQueueCapacity(0).build())
                .buildMailer();
        admission = new MailSendAdmission(places, 0, MailSendRejectedException::new, now::get);
        admission.onOpening(openings::incrementAndGet);
        mailer = spy(owner);
        doReturn(admission).when(mailer).requireAdmission();
        doReturn(true).when(mailer).supportsPoolCapacity();
        final var view = mock(Mailer.Capacity.class);
        doReturn(view).when(mailer).capacity();
        when(view.hasPoolCapacity()).thenAnswer(call -> check.getAsBoolean());

        final var dispatcher = manualDispatcher(mailer);
        doAnswer(call -> {
            // Each lookup retains its own answer until the registration requests another one.
            final var lookup = mock(CapacityDispatcher.PoolCheck.class);
            doReturn(shared).when(lookup).answer();
            return lookup;
        }).when(dispatcher).requestPoolCheck();
        final var options = owner.capacity().listener()
                .withParallelism(places)
                .withGrantExpiry(LIFETIME)
                .withExecutor(callbacks)
                .onAdmissionGrantedWhenPoolHasRoom(read);
        registration = new CapacityRegistrationImpl(dispatcher, options, false);
    }

    /** Drive the real decision under its production lock, with the test choosing when to inspect. */
    static CapacityDispatcher manualDispatcher(final MailerImpl mailer) {
        final var dispatcher = spy(new CapacityDispatcher(mailer));
        doNothing().when(dispatcher).requestInspection();
        return dispatcher;
    }

    static Runnable offer(final CapacityRegistrationImpl registration, final long opening, final long poolChange) {
        synchronized (registration.decisions()) {
            final MailSendAdmission gate = registration.mailer().requireAdmission();
            return registration.nextOffer(opening, poolChange, gate.placesForOffers());
        }
    }

    void pause() {
        registration.pause();
    }

    void resume() {
        registration.resume();
    }

    long wakeGeneration() {
        synchronized (registration.decisions()) {
            return registration.wakeGeneration();
        }
    }

    void wake() {
        registration.wakeUp();
    }

    void signal() {
        poolChanges++;
    }

    void expire() {
        now.addAndGet(LIFETIME.toNanos());
    }

    SendReservation reserve() {
        return new SendReservationBuilderImpl(mailer).reserveIfAvailable().orElseThrow();
    }

    int held() {
        return admission.reservedCount();
    }

    void checkHeld(final int count) {
        assertThat(held()).isEqualTo(count);
    }

    void sharedUnavailable() {
        shared = CapacityDispatcher.PoolAnswer.UNAVAILABLE;
        try {
            assertThat(inspect()).isNull();
        } finally {
            shared = CapacityDispatcher.PoolAnswer.AVAILABLE;
        }
    }

    Runnable inspect() {
        return offer(registration, openings.get(), poolChanges);
    }

    @Override
    public void close() throws Exception {
        registration.close();
        admission.stop();
        owner.close();
    }
}
