package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.simplejavamail.internal.telemetry.MailSendTelemetryReport;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static java.util.Collections.emptyList;

class MailSendTelemetryRecorderTest {
    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void aBrokenTimerStillFinishesTheSpanAndDeliversTheSameAcceptedOutcome(final int failedRead) {
        final var runtime = mock(MailSendTelemetryBridge.Runtime.class);
        final var captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final var telemetry = mock(MailSendTelemetryBridge.Attempt.class);
        when(runtime.captureContext()).thenReturn(captured);
        when(captured.beginSend(any(), any())).thenReturn(telemetry);
        final var outcomes = new ArrayList<MailSendOutcome>();
        final var ticks = new AtomicLong();
        final var notifier = MailSendObserverNotifier.builder()
                .handlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                .clock(() -> {
                    if (ticks.incrementAndGet() == failedRead) {
                        throw new IllegalStateException("private timing details");
                    }
                    return ticks.get();
                })
                .telemetry(runtime)
                .build();
        final var snapshot = new MailSubmissionImpl.Snapshot();
        final var attempt = notifier.beginSubmission(mock(Email.class), snapshot);
        final var receipt = mock(MailSubmissionReceipt.class);
        when(receipt.getStatus()).thenReturn(MailSubmissionStatus.ACCEPTED);
        attempt.diagnostics().useAsyncScheduling();
        attempt.readyForAdmission();
        attempt.started();
        attempt.completeSuccessfully(receipt);
        final var send = new MailSubmissionImpl(java.util.concurrent.CompletableFuture.completedFuture(receipt), () -> { }, snapshot);
        assertThat(outcomes).singleElement().isSameAs(send.getOutcome().join());
        assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipt);
        assertThat(outcomes.get(0).getDiagnostics()).isEmpty();
        verify(telemetry).complete(argThat(report -> report.isSuccessful() && report.getElapsed() == null
                && report.getSubmissionStatus() == MailSubmissionStatus.ACCEPTED));
    }

    @Test
    void disabledObservationDoesNotReadTheEmailOrCreateTimingAndScopes() throws Exception {
        final Email email = mock(Email.class);
        final MailSendAttempt attempt = MailSendObserverNotifier.builder().build().beginAttempt(email);
        assertThat(attempt.observesTelemetry()).isFalse();
        assertThat(attempt.attachTelemetry()).isNull();
        assertThat(attempt.diagnostics()).isSameAs(MailSendDiagnosticsRecorder.unobserved());
        assertThat(field(attempt, "observationId")).isNull();
        assertThat(field(attempt.diagnostics(), "clock")).isNull();
        verifyNoInteractions(email);
    }

    @Test
    void exceptionalSdkCallsCannotReplaceSendWorkAndReferencesAreRetired() throws Exception {
        final MailSendTelemetryBridge.CapturedContext captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final MailSendTelemetryBridge.Attempt parent = mock(MailSendTelemetryBridge.Attempt.class);
        final MailSendTelemetryBridge.Submission child = mock(MailSendTelemetryBridge.Submission.class);
        final MailSendTelemetryBridge.Scope parentScope = mock(MailSendTelemetryBridge.Scope.class);
        final MailSendTelemetryBridge.Scope childScope = mock(MailSendTelemetryBridge.Scope.class);
        when(captured.beginSend(any(), any())).thenReturn(parent);
        when(parent.makeCurrent()).thenReturn(parentScope);
        when(parent.beginSubmission(false)).thenReturn(child);
        when(child.makeCurrent()).thenReturn(childScope);
        doThrow(new IllegalStateException("private SDK text")).when(childScope).close();
        doThrow(new IllegalStateException("private SDK text")).when(parentScope).close();
        doThrow(new IllegalStateException("private SDK text")).when(parent).complete(any());
        final MailSendTelemetryRecorder recorder = MailSendTelemetryRecorder.begin(captured, UUID.randomUUID(), Instant.EPOCH);
        final MailSendTelemetryBridge.Scope work = recorder.attach();
        recorder.submissionInvoked(false);
        assertThatCode(() -> {
            recorder.submissionCompleted(true, MailSubmissionStatus.ACCEPTED, null, null, null);
            work.close();
            recorder.complete(report(true, null));
            recorder.complete(report(true, null));
        }).doesNotThrowAnyException();
        verify(child).complete(true, MailSubmissionStatus.ACCEPTED, null, null, null);
        verify(parent, times(1)).complete(any());
        final var order = inOrder(childScope, parentScope);
        order.verify(childScope).close();
        order.verify(parentScope).close();
        for (String field : new String[] { "attempt", "submission", "submissionScope" }) {
            assertThat(field(recorder, field)).isNull();
        }
    }

    @Test
    void failedSubmissionAttachmentStillTracksTheActualInvocationResultAndRetiresReferences() throws Exception {
        final MailSendTelemetryBridge.CapturedContext captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final MailSendTelemetryBridge.Attempt parent = mock(MailSendTelemetryBridge.Attempt.class);
        final MailSendTelemetryBridge.Submission child = mock(MailSendTelemetryBridge.Submission.class);
        when(captured.beginSend(any(), any())).thenReturn(parent);
        when(parent.beginSubmission(true)).thenReturn(child);
        when(child.makeCurrent()).thenThrow(new IllegalStateException("private SDK text"));
        final MailSendTelemetryRecorder recorder = MailSendTelemetryRecorder.begin(captured, UUID.randomUUID(), Instant.EPOCH);
        assertThatCode(() -> recorder.submissionInvoked(true)).doesNotThrowAnyException();
        recorder.submissionCompleted(true, MailSubmissionStatus.ACCEPTED, null, null, null);
        recorder.complete(report(true, null));
        verify(child, times(1)).complete(true, MailSubmissionStatus.ACCEPTED, null, null, null);
        verify(parent, times(1)).complete(any());
        assertThat(field(recorder, "submission")).isNull();
        assertThat(field(recorder, "submissionScope")).isNull();
    }

    @Test
    void acceptedReceiptAndCallerFailureSurviveCleanupFailureAndCompleteOnlyOnce() throws Exception {
        final MailSendTelemetryBridge.Runtime runtime = mock(MailSendTelemetryBridge.Runtime.class);
        final MailSendTelemetryBridge.CapturedContext captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final MailSendTelemetryBridge.Attempt telemetry = mock(MailSendTelemetryBridge.Attempt.class);
        final MailSendTelemetryBridge.Submission submission = mock(MailSendTelemetryBridge.Submission.class);
        when(runtime.captureContext()).thenReturn(captured);
        when(captured.beginSend(any(), any())).thenReturn(telemetry);
        when(telemetry.beginSubmission(anyBoolean())).thenReturn(submission);
        when(submission.makeCurrent()).thenReturn(() -> { });
        final List<MailSendOutcome> outcomes = new ArrayList<>();
        final Email email = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank().buildEmail();
        final MailSendAttempt attempt = MailSendObserverNotifier.builder()
                .handlers(org.simplejavamail.api.mailer.MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                .telemetry(runtime)
                .build()
                .beginAttempt(email);
        final MailSubmissionReceipt receipt = MailSubmissionReceiptImpl.builder()
                .submittedAt(Instant.EPOCH)
                .status(MailSubmissionStatus.ACCEPTED)
                .recipientResults(emptyList())
                .retryDisposition(MailRetryDisposition.DO_NOT_RETRY)
                .build();
        final RuntimeException failure = new IllegalStateException("cleanup failed");
        attempt.readyForAdmission();
        attempt.prepared(email);
        attempt.started();
        attempt.diagnostics().startConnectionAcquisition();
        attempt.diagnostics().startSubmission();
        attempt.submissionInvoked(false);
        attempt.submissionReturned(receipt, true);
        attempt.diagnostics().startCleanup();
        attempt.completeWithFailure(failure);
        attempt.completeWithFailure(failure);
        attempt.completeSuccessfully(receipt);
        assertThat(outcomes).hasSize(1);
        final MailSendOutcome outcome = outcomes.get(0);
        assertThat(outcome.isSuccessful()).isFalse();
        assertThat(outcome.isSuccessfulAndFullyAccepted()).isFalse();
        assertThat(outcome.getSubmissionReceipt()).containsSame(receipt);
        assertThat(outcome.getFailure()).containsSame(failure);
        assertThat(outcome.getDiagnostics().orElseThrow().getCleanup().isFailureObservedHere()).isTrue();
        assertThat(((SubmissionEvidence) field(attempt, "evidence")).receipt()).isNull();
        verify(submission).complete(true, MailSubmissionStatus.ACCEPTED, null, null, null);
        verify(telemetry).complete(argThat(report -> !report.isSuccessful()
                && report.getSubmissionStatus() == MailSubmissionStatus.ACCEPTED && report.getFailure() == failure));
    }

    @ParameterizedTest
    // Both outcomes reach the public observer. The telemetry-only case also proves a retained receipt.
    @CsvSource({"false, false", "true, false", "true, true"})
    void retryReceiptAuthorityChangesOnlyWhenAnotherInvocationStarts(final boolean observeResults, final boolean anotherInvocationStarts) {
        final MailSendTelemetryBridge.Runtime runtime = mock(MailSendTelemetryBridge.Runtime.class);
        final MailSendTelemetryBridge.CapturedContext captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final MailSendTelemetryBridge.Attempt telemetry = mock(MailSendTelemetryBridge.Attempt.class);
        final MailSendTelemetryBridge.Submission submission = mock(MailSendTelemetryBridge.Submission.class);
        when(runtime.captureContext()).thenReturn(captured);
        when(captured.beginSend(any(), any())).thenReturn(telemetry);
        when(telemetry.beginSubmission(anyBoolean())).thenReturn(submission);
        when(submission.makeCurrent()).thenReturn(() -> { });
        final AtomicReference<MailSendOutcome> outcome = new AtomicReference<>();
        final MailSendAttempt attempt = MailSendObserverNotifier.builder()
                .handlers(observeResults ? org.simplejavamail.api.mailer.MailSendHandlers.builder().withResultObserver(outcome::set).build() : null)
                .telemetry(runtime)
                .build()
                .beginAttempt(SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank().buildEmail());
        final MailSubmissionReceipt refusal = MailSubmissionReceiptImpl.builder()
                .submittedAt(Instant.EPOCH)
                .status(MailSubmissionStatus.REJECTED)
                .recipientResults(emptyList())
                .retryDisposition(MailRetryDisposition.SAFE_TO_RETRY_ALL)
                .build();
        final RuntimeException failure = new IllegalStateException("later provider invocation failed");
        attempt.diagnostics().startSubmission();
        attempt.submissionInvoked(false);
        attempt.submissionReturned(refusal, false);
        attempt.diagnostics().continuingAfterSubmissionRefusal();
        attempt.diagnostics().startRetryWait();
        attempt.diagnostics().retryWaitCompleted();
        if (anotherInvocationStarts) {
            attempt.diagnostics().startSubmission();
            attempt.submissionInvoked(false);
            attempt.submissionFailed(failure);
        } else {
            attempt.diagnostics().startConnectionAcquisition();
            attempt.diagnostics().failed();
        }
        attempt.completeWithFailure(failure);
        verify(telemetry).complete(argThat(report -> !report.isSuccessful()
                && report.getSubmissionStatus() == (anotherInvocationStarts ? null : MailSubmissionStatus.REJECTED)
                && report.getFailure() == failure));
        if (observeResults) {
            if (anotherInvocationStarts) {
                assertThat(outcome.get().getSubmissionReceipt()).isEmpty();
            } else {
                assertThat(outcome.get().getSubmissionReceipt()).containsSame(refusal);
            }
            assertThat(outcome.get().getFailure()).containsSame(failure);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aProviderExceptionEndsItsOwnMeasurementAndSubmissionSpan(final boolean hasReceipt) {
        final var clock = new AtomicLong();
        final var runtime = mock(MailSendTelemetryBridge.Runtime.class);
        final var captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final var telemetry = mock(MailSendTelemetryBridge.Attempt.class);
        final var first = mock(MailSendTelemetryBridge.Submission.class);
        final var second = mock(MailSendTelemetryBridge.Submission.class);
        when(runtime.captureContext()).thenReturn(captured);
        when(captured.beginSend(any(), any())).thenReturn(telemetry);
        when(telemetry.beginSubmission(false)).thenReturn(first, second);
        when(first.makeCurrent()).thenReturn(() -> { });
        when(second.makeCurrent()).thenReturn(() -> { });
        final var observed = new AtomicReference<MailSendOutcome>();
        final var attempt = MailSendObserverNotifier.builder()
                .handlers(MailSendHandlers.builder().withResultObserver(observed::set).build())
                .clock(clock::get).telemetry(runtime).build().beginAttempt(mock(Email.class));
        final var diagnostics = attempt.diagnostics();
        diagnostics.enableSubmissionHistory();
        final var refusal = mock(MailSubmissionReceipt.class);
        when(refusal.getStatus()).thenReturn(MailSubmissionStatus.REJECTED);
        diagnostics.startSubmission();
        attempt.submissionInvoked(false);
        clock.addAndGet(5);
        attempt.submissionReturned(refusal, false);
        diagnostics.submissionStep(1, refusal, null, true);
        diagnostics.continuingAfterSubmissionRefusal();

        final var partial = mock(MailSubmissionReceipt.class);
        when(partial.getStatus()).thenReturn(MailSubmissionStatus.PARTIALLY_ACCEPTED);
        final var failure = hasReceipt ? new MailSubmissionException("partial", new MessagingException(), partial)
                : new IllegalStateException("no new receipt");
        diagnostics.startSubmission();
        clock.addAndGet(3); // Adapter selection counts toward total submission time only.
        attempt.submissionInvoked(false);
        clock.addAndGet(19);
        attempt.submissionFailed(failure);
        clock.addAndGet(7); // Deciding whether to replay must not extend the invocation.
        diagnostics.submissionStep(2, attempt.submissionEvidence().receipt(), null, true);
        attempt.completeWithFailure(failure);

        final var report = observed.get().getDiagnostics().orElseThrow();
        assertThat(report.getSubmissionHistory()).extracting(step -> step.getElapsed())
                .containsExactly(Duration.ofNanos(5), Duration.ofNanos(19));
        assertThat(report.getSubmission().getElapsed()).isEqualTo(Duration.ofNanos(27));
        if (hasReceipt) {
            assertThat(observed.get().getSubmissionReceipt()).containsSame(partial);
        } else {
            assertThat(observed.get().getSubmissionReceipt()).isEmpty();
        }
        final var status = hasReceipt ? MailSubmissionStatus.PARTIALLY_ACCEPTED : null;
        verify(first).complete(false, MailSubmissionStatus.REJECTED, null, null, null);
        verify(second).complete(false, status, failure, null, null);
        verify(telemetry).complete(argThat(result -> result.getSubmissionStatus() == status));
    }

    @Test
    void telemetryOnlyMeasurementsDoNotRetainPublicHistoriesOrProgress() throws Exception {
        final MailSendTelemetryBridge.CapturedContext captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        when(captured.beginSend(any(), any())).thenReturn(mock(MailSendTelemetryBridge.Attempt.class));
        final MailSendTelemetryRecorder telemetry = MailSendTelemetryRecorder.begin(captured, UUID.randomUUID(), Instant.EPOCH);
        final MailSendDiagnosticsRecorder diagnostics = MailSendDiagnosticsRecorder.builder().clock(System::nanoTime).telemetry(telemetry).build();
        diagnostics.enableSubmissionHistory();
        diagnostics.beginConnectionStep("relay", "localhost", 25);
        diagnostics.failedConnectionStep("test");
        diagnostics.skippedConnection("relay", "localhost", 25, "cached");
        assertThat(field(diagnostics, "connectionHistory")).isNull();
        assertThat(field(diagnostics, "submissionHistory")).isNull();
        assertThat(field(diagnostics, "progress")).isNull();
    }

    private static Object field(final Object owner, final String name) throws Exception {
        final Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static MailSendTelemetryReport report(final boolean successful, final Throwable failure) {
        return MailSendTelemetryReport.builder()
                .successful(successful)
                .failure(failure)
                .elapsed(Duration.ZERO)
                .build();
    }
}
