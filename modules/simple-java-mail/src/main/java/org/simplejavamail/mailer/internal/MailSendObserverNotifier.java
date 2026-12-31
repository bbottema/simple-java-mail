package org.simplejavamail.mailer.internal;

import lombok.Builder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendResultObserver;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/** Owns shared callback choices and one bounded progress dispatcher; each send retains only its own generated choices. */
final class MailSendObserverNotifier {
    private static final Logger LOGGER = LoggerFactory.getLogger(MailSendObserverNotifier.class);
    @Nullable private final MailSendHandlers handlers;
    @Nullable private final Function<UUID, MailSendHandlers> handlersFactory;
    private final Supplier<UUID> idGenerator;
    private final boolean loggingOnly;
    private final MailSendProgressDispatcher progressDispatcher = new MailSendProgressDispatcher();
    final MailSendReportingWarnings warnings = new MailSendReportingWarnings();
    @Nullable private final MailSendTelemetryBridge.Runtime telemetry;
    private final LongSupplier clock;

    MailSendObserverNotifier(@Nullable final MailSendResultObserver observer, final boolean loggingOnly) {
        this(observer == null ? null : MailSendHandlers.builder().withResultObserver(observer).build(),
                null, null, loggingOnly, null, null);
    }

    @Builder
    private MailSendObserverNotifier(@Nullable final MailSendHandlers handlers,
            @Nullable final Function<UUID, MailSendHandlers> handlersFactory, @Nullable final Supplier<UUID> idGenerator,
            final boolean loggingOnly, @Nullable final MailSendTelemetryBridge.Runtime telemetry, @Nullable final LongSupplier clock) {
        this.handlers = handlers;
        this.handlersFactory = handlersFactory;
        this.idGenerator = idGenerator == null ? UUID::randomUUID : idGenerator;
        this.loggingOnly = loggingOnly;
        this.telemetry = telemetry;
        this.clock = clock == null ? System::nanoTime : clock;
    }

    @NotNull MailSendAttempt beginAttempt(@NotNull final Email email) { return beginAttempt(email, null); }

    @NotNull MailSendAttempt beginAttempt(@NotNull final Email email, @Nullable final MailSendControl control) {
        return beginAttempt(email, control, null);
    }

    @NotNull MailSendAttempt beginSubmission(@NotNull final Email email, @NotNull final MailSubmissionImpl.Snapshot outcome) {
        return beginAttempt(email, null, outcome);
    }

    private MailSendAttempt beginAttempt(final Email email, @Nullable final MailSendControl control,
            @Nullable final MailSubmissionImpl.Snapshot outcome) {
        final boolean sharedReporting = hasResultObserver(handlers) || observesProgress(handlers) || telemetry != null;
        final boolean reporting = sharedReporting || handlersFactory != null;
        if (outcome == null && !reporting) {
            nextObservationId();
            return MailSendAttempt.unobserved();
        }
        final var attempt = MailSendAttempt.builder()
                .notifier(this)
                .loggingOnly(loggingOnly)
                .control(control)
                .submissionOutcome(outcome);
        // Read before an application hook can change the Email. An absent ID is a successful read.
        boolean messageIdRead;
        try {
            attempt.initialMessageId(email.getId());
            messageIdRead = true;
        } catch (RuntimeException unavailableMessageId) {
            messageIdRead = false;
        }
        final UUID id = nextObservationId();
        if (!messageIdRead) {
            warnings.unavailable(MailSendReportingWarnings.Detail.MESSAGE_ID, id);
        }
        attempt.observationId(id)
                .requestedAt(Instant.now())
                .requestedAtNanos(reporting ? startTiming(id) : null);
        final MailSendHandlers generated;
        try {
            generated = handlersFactory == null ? null : requireNonNull(handlersFactory.apply(id), "sendHandlersFactory returned null");
        } catch (RuntimeException failure) {
            attempt.build().completeWithFailure(failure);
            throw failure;
        }
        if (outcome == null && !sharedReporting && !hasResultObserver(generated) && !observesProgress(generated)) {
            return MailSendAttempt.unobserved();
        }
        return attempt.generatedHandlers(generated).build();
    }

    private UUID nextObservationId() {
        return requireNonNull(idGenerator.get(), "sendIdGenerator returned null");
    }

    @Nullable
    private Long startTiming(final UUID id) {
        try {
            return clock.getAsLong();
        } catch (RuntimeException unavailableClock) {
            warnings.unavailable(MailSendReportingWarnings.Detail.DIAGNOSTICS, id);
            return null;
        }
    }

    @Nullable MailSendTelemetryBridge.CapturedContext captureTelemetryContext() { return MailSendTelemetryRecorder.capture(telemetry); }

    boolean observesResults(@Nullable final MailSendHandlers generated) {
        return hasResultObserver(handlers) || hasResultObserver(generated);
    }

    private static boolean hasResultObserver(@Nullable final MailSendHandlers choice) {
        return choice != null && choice.getResultObserver() != null;
    }

    private static boolean observesProgress(@Nullable final MailSendHandlers choice) {
        return choice != null && choice.getProgressObserver() != null;
    }

    @Nullable MailSendProgressRecorder progressRecorder(final UUID id, @Nullable final String initialMessageId,
            @Nullable final MailSendHandlers generated, final long requestedAtNanos) {
        if (!observesProgress(handlers) && !observesProgress(generated)) { return null; }
        return MailSendProgressRecorder.builder()
                .dispatcher(progressDispatcher)
                .observationId(id)
                .initialMessageId(initialMessageId)
                .clock(clock)
                .targets(MailSendProgressDispatcher.targets(handlers, generated))
                .requestedAtNanos(requestedAtNanos)
                .build();
    }

    MailSendDiagnosticsRecorder diagnosticsRecorder(final boolean observeResults, @Nullable final MailSendProgressRecorder progress,
            @Nullable final MailSendTelemetryRecorder telemetry, @Nullable final Long requestedAtNanos) {
        if (!observeResults && progress == null && telemetry == null) {
            return MailSendDiagnosticsRecorder.unobserved();
        }
        return MailSendDiagnosticsRecorder.builder()
                .clock(requestedAtNanos != null && (observeResults || telemetry != null) ? clock : null)
                .requestedAtNanos(requestedAtNanos)
                .progress(progress)
                .telemetry(telemetry)
                .retainHistory(observeResults && requestedAtNanos != null)
                .build();
    }

    void closeProgress() { progressDispatcher.close(); }

    void notifyCompletion(final MailSendOutcome outcome, @Nullable final MailSendHandlers generated) {
        notifyCompletion(handlers, outcome);
        notifyCompletion(generated, outcome);
    }

    private void notifyCompletion(@Nullable final MailSendHandlers choice, final MailSendOutcome outcome) {
        if (!hasResultObserver(choice)) { return; }
        final MailSendResultObserver observer = choice.getResultObserver();
        final Runnable notification = () -> {
            try { observer.onMailSendCompleted(outcome); }
            catch (RuntimeException failure) {
                MailSendReportingWarnings.observerFailure(LOGGER, "Mail send observer failed; ignoring observer exception", failure);
            }
        };
        if (choice.getResultObserverExecutor() == null) { notification.run(); }
        else {
            try { choice.getResultObserverExecutor().execute(notification); }
            catch (RuntimeException rejection) {
                MailSendReportingWarnings.observerFailure(LOGGER, "Mail send observer notification was not handed off; leaving the send result unchanged", rejection);
            }
        }
    }
}
