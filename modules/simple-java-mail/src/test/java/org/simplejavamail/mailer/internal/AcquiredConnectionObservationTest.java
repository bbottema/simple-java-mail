package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

import java.util.Properties;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Exercises the narrow boundary between physical setup and ownership of a usable lease, independently of routing. */
class AcquiredConnectionObservationTest {

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void eitherLeaseMayReturnFirstEvenWhenHandbackFails(final boolean originalFirst) throws Exception {
		final Session session = Session.getInstance(new Properties());
		final var selected = mock(SelectedPoolTransport.class);
		when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		final var first = lease(session);
		final var replacement = lease(session);
		when(selected.acquireTransport(any(), any(), any())).thenReturn(first, replacement);
		final var failure = new IllegalStateException("return failed");
		final var failing = originalFirst ? first : replacement;
		doAnswer(call -> {
			assertThat(catchThrowable(MailSendOperations::rejectNestedConnectionCheck)).isInstanceOf(IllegalStateException.class);
			throw failure;
		}).when(failing).signalTransportUsed();
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class));
			 var a = acquire(session, selected, control);
			 var b = acquire(session, selected, control)) {
			final var retiring = originalFirst ? a : b;
			assertThat(catchThrowable(retiring::close)).isSameAs(failure);
			retiring.close();
			assertThat(catchThrowable(MailSendOperations::rejectNestedConnectionCheck)).isInstanceOf(IllegalStateException.class);
		}
		MailSendOperations.rejectNestedConnectionCheck();
		verify(first).signalTransportUsed();
		verify(replacement).signalTransportUsed();
	}

	@Test
	void aFailedPickupGuardsCleanupAndLeavesTheCallerFreeToCheckAgain() throws Exception {
		final Session session = Session.getInstance(new Properties());
		final var selected = mock(SelectedPoolTransport.class);
		final var resource = lease(session);
		final var failure = new IllegalArgumentException("pickup failed");
		when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		when(selected.acquireTransport(any(), any(), any())).thenReturn(resource);
		when(resource.getTransport()).thenThrow(failure);
		doAnswer(call -> {
			assertThat(catchThrowable(MailSendOperations::rejectNestedConnectionCheck)).isInstanceOf(IllegalStateException.class);
			return null;
		}).when(resource).signalTransportFailed();
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			assertThat(catchThrowable(() -> acquire(session, selected, control))).isSameAs(failure);
			assertThat(failure.getSuppressed()).isEmpty();
		}
		verify(resource).signalTransportFailed();
		MailSendOperations.rejectNestedConnectionCheck();
	}

	private static AcquiredMailTransport acquire(final Session session, final SelectedPoolTransport selected,
			final MailSendControl control) throws Exception {
		return AcquiredMailTransport.acquire(session, selected, control, PoolConnectionObserver.NONE,
				MailSendDiagnosticsRecorder.unobserved());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void cancelledHandoffDoesNotPublishRecoveryAndReleasesExactlyOnce(final boolean releaseFails) throws Exception {
		final Session session = Session.getInstance(new Properties());
		final SelectedPoolTransport selected = mock(SelectedPoolTransport.class);
		when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		final LifecycleDelegatingTransport lease = lease(session);
		final PoolConnectionObserver.Attempt observation = mock(PoolConnectionObserver.Attempt.class);
		final RuntimeException cleanupFailure = new IllegalStateException("fixture lease release failure");
		if (releaseFails) {
			doThrow(cleanupFailure).when(lease).signalTransportUsed();
		}
		try (MailSendControl control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			when(selected.acquireTransport(any(), any(), any())).thenAnswer(invocation -> {
				final PoolConnectionObserver scoped = invocation.getArgument(1);
				scoped.connectionStarting(lease.getTransport()).connected();
				verify(observation, never()).connected(); // Physical success alone does not establish a usable handoff.
				control.requestCancellation();
				return lease;
			});
			final Throwable failure = catchThrowable(() -> AcquiredMailTransport.acquire(session, selected, control, observer(observation),
					MailSendDiagnosticsRecorder.unobserved()));
			assertThat(failure).isInstanceOf(MailSendCancelledException.class);
			if (releaseFails) {
				assertThat(failure.getSuppressed()).containsExactly(cleanupFailure);
			} else {
				assertThat(failure.getSuppressed()).isEmpty();
			}
			verify(observation, never()).connected();
			verify(observation, never()).failed(any());
			verify(observation).abandoned();
			verify(lease).signalTransportUsed();
			verify(lease, never()).signalTransportFailed();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void expiryDuringPickupReturnsAHealthyLeaseWithoutAnnouncingRecovery(final boolean limited) {
		final var session = Session.getInstance(new Properties());
		final var selected = mock(SelectedPoolTransport.class);
		final var budget = mock(SelectedPoolTransport.BorrowingBudget.class);
		when(selected.startBorrowing(any())).thenReturn(budget);
		final var lease = lease(session);
		final var observation = mock(PoolConnectionObserver.Attempt.class);
		final var expiry = new BatchTransportException(MailFailureKind.CAPACITY, "late handoff", new TimeoutException());
		final var cleanup = new IllegalStateException("return failed");
		final var physical = lease.getTransport();
		when(lease.getTransport()).thenAnswer(read -> {
			when(budget.claimNanos()).thenThrow(expiry);
			return physical;
		});
		doThrow(cleanup).when(lease).signalTransportUsed();
		when(selected.acquireTransport(any(), any(), same(budget))).thenReturn(lease);
		when(selected.tryAcquireTransport(any(), any(), same(budget))).thenReturn(lease);
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			final var diagnostics = MailSendDiagnosticsRecorder.unobserved();
			final Throwable failure = catchThrowable(() -> {
				if (limited) {
					AcquiredMailTransport.tryAcquirePooled(selected, control, observer(observation), diagnostics, budget);
				} else {
					AcquiredMailTransport.acquire(session, selected, control, observer(observation), diagnostics);
				}
			});
			assertThat(failure).isSameAs(expiry);
			assertThat(failure.getSuppressed()).containsExactly(cleanup);
			verify(lease).signalTransportUsed();
			verify(lease, never()).signalTransportFailed();
			verify(observation).abandoned();
			verifyNoMoreInteractions(observation);
		}
	}

	@Test
	void failedHandleReadStillSettlesTheClaimAndPreservesTheOriginalFailure() {
		final Session session = Session.getInstance(new Properties());
		final SelectedPoolTransport selected = mock(SelectedPoolTransport.class);
		when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		final LifecycleDelegatingTransport lease = lease(session);
		final PoolConnectionObserver.Attempt observation = mock(PoolConnectionObserver.Attempt.class);
		final IllegalStateException primary = new IllegalStateException("lease read failed");
		final IllegalStateException secondary = new IllegalStateException("disposal failed");
		when(selected.acquireTransport(any(), any(), any())).thenReturn(lease);
		when(lease.getTransport()).thenThrow(primary);
		doThrow(secondary).when(lease).signalTransportFailed();
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			assertThat(catchThrowable(() -> AcquiredMailTransport.acquire(session, selected, control, observer(observation),
					MailSendDiagnosticsRecorder.unobserved()))).isSameAs(primary);
			assertThat(primary.getSuppressed()).containsExactly(secondary);
			verify(lease).signalTransportFailed();
			verify(lease, never()).signalTransportUsed();
			verify(observation).abandoned();
		}
	}

	@Test
	void healthyReusedLeasePublishesRecoveryWithoutInventingPhysicalSetup() throws Exception {
		final Session session = Session.getInstance(new Properties());
		final SelectedPoolTransport selected = mock(SelectedPoolTransport.class);
		when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		final LifecycleDelegatingTransport lease = lease(session);
		final PoolConnectionObserver.Attempt observation = mock(PoolConnectionObserver.Attempt.class);
		when(selected.acquireTransport(any(), any(), any())).thenReturn(lease);
		try (MailSendControl control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			final AcquiredMailTransport acquired = AcquiredMailTransport.acquire(session, selected, control, observer(observation),
					MailSendDiagnosticsRecorder.unobserved());
			verify(observation).connected();
			verify(observation, never()).failed(any());
			verify(observation, never()).abandoned();
			acquired.close();
			acquired.close();
			verify(lease).signalTransportUsed();
			verify(lease, never()).signalTransportFailed();
		}
	}

	private static PoolConnectionObserver observer(final PoolConnectionObserver.Attempt observation) {
		return new PoolConnectionObserver() {
			@Override
			public Attempt connectionStarting() {
				return observation;
			}
		};
	}

	private static LifecycleDelegatingTransport lease(final Session session) {
		final LifecycleDelegatingTransport lease = mock(LifecycleDelegatingTransport.class);
		final Transport transport = mock(Transport.class);
		when(lease.getSessionUsedToObtainTransport()).thenReturn(session);
		when(lease.getTransport()).thenReturn(transport);
		return lease;
	}
}
