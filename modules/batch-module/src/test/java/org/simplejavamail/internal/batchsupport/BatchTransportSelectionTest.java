package org.simplejavamail.internal.batchsupport;

import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Collections;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BatchTransportSelectionTest {

	@ParameterizedTest
	@CsvSource({"false,false", "false,true", "true,false", "true,true"})
	void validationAndMembershipChangesShareTheOriginalBudget(final boolean immediateAttempt, final boolean unsupported) throws Exception {
		final var pools = new BatchSupport();
		final var group = UUID.randomUUID();
		final var session = session();
		final var joining = session();
		final var time = new AtomicLong();
		final var rejected = new IllegalArgumentException("cannot abort");
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
			 var checks = mockStatic(MailTransportLifecycleResolver.class)) {
			pools.registerToCluster(configuration(), group, session, mock(SendingAllowance.class));
			final var selected = pools.selectTransport(group, session, true, null);
			final var budget = selected.startBorrowing(time::get);
			final var passes = new AtomicInteger();
			checks.when(() -> MailTransportLifecycleResolver.requireAbortSupport(any(Session.class))).thenAnswer(check -> {
				if (passes.incrementAndGet() == 1) {
					time.addAndGet(SECONDS.toNanos(1) / 2);
					pools.registerToCluster(configuration(), group, joining, mock(SendingAllowance.class));
				} else {
					time.addAndGet(SECONDS.toNanos(1) / 2);
					if (unsupported) {
						throw rejected;
					}
				}
				return null;
			});
			final Throwable failure = catchThrowable(() -> {
				if (immediateAttempt) {
					selected.tryAcquireTransport(control, PoolConnectionObserver.NONE, budget).signalTransportUsed();
				} else {
					selected.acquireTransport(control, PoolConnectionObserver.NONE, budget).signalTransportUsed();
				}
			});
			if (unsupported) {
				assertThat(failure).isSameAs(rejected);
			} else {
				assertThat(failure).isInstanceOf(BatchTransportException.class).hasRootCauseInstanceOf(TimeoutException.class);
			}
			assertThat(passes).hasValue(2);
			verify(session, never()).getTransport();
			verify(joining, never()).getTransport();
		} finally {
			pools.shutdownConnectionPools(session).get(5, SECONDS);
			pools.shutdownConnectionPools(joining).get(5, SECONDS);
		}
	}

	@ParameterizedTest
	@CsvSource({"false,false", "true,false", "false,true", "true,true"})
	void setupMayFinishLateButOnlyAnImmediateRequestCanStillUseIt(final boolean immediateAttempt, final boolean zero) throws Exception {
		final var pools = new BatchSupport();
		final var group = UUID.randomUUID();
		final var member = session();
		final var settings = configuration();
		if (zero) {
			when(settings.getConnectionPoolClaimTimeout()).thenReturn(Duration.ZERO);
		}
		final var time = new AtomicLong();
		final var transport = member.getTransport();
		doAnswer(call -> {
			time.addAndGet(SECONDS.toNanos(4));
			return null;
		}).when(transport).connect();
		pools.registerToCluster(settings, group, member, mock(SendingAllowance.class));
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			final var selected = pools.selectTransport(group, member, true, null);
			final var budget = selected.startBorrowing(time::get);
			final Throwable failure = catchThrowable(() -> {
				final var lease = immediateAttempt ? selected.tryAcquireTransport(control, PoolConnectionObserver.NONE, budget)
						: selected.acquireTransport(control, PoolConnectionObserver.NONE, budget);
				lease.signalTransportUsed();
			});
			if (zero) {
				assertThat(failure).isNull();
			} else {
				assertThat(failure).isInstanceOf(BatchTransportException.class).hasRootCauseInstanceOf(TimeoutException.class);
			}
			assertThat(selected.hasCapacity()).isTrue();
			assertAcquiredFrom(selected, member);
			verify(transport).connect();
		} finally {
			pools.shutdownConnectionPools(member).get(5, SECONDS);
		}
	}

	@Test
	void lostPlaceIsDistinctFromExpiredClaimAndSelection() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var busy = session();
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), cluster, busy, mock(SendingAllowance.class));
			final var selected = batch.trySelectAvailableTransport(cluster, control, member -> true, 0);
			assertThat(selected).isNotNull();
			assertThat(selected.startBorrowing(() -> 0).remainingNanos()).isEqualTo(SECONDS.toNanos(1));
			assertThat(selected.hasCapacity()).isTrue();
			final var lease = selected.acquireTransport(control);
			assertThat(selected.hasCapacity()).isFalse();
			try {
				assertThat(batch.trySelectAvailableTransport(cluster, control, member -> true, 0)).isNull();
				assertThat(selected.tryAcquireTransport(control, PoolConnectionObserver.NONE, selected.startBorrowing(System::nanoTime))).isNull();
				final var time = new AtomicLong();
				final var exhausted = selected.startBorrowing(time::get);
				time.set(SECONDS.toNanos(1));
				assertThatThrownBy(() -> selected.tryAcquireTransport(control, PoolConnectionObserver.NONE, exhausted))
						.isInstanceOf(BatchTransportException.class);
				assertThatThrownBy(() -> selected.awaitCapacity(control, exhausted, () -> { })).isInstanceOf(BatchTransportException.class);
				assertThatThrownBy(() -> batch.trySelectAvailableTransport(cluster, control, member -> true, time.get()))
						.isInstanceOf(BatchTransportException.class);
			} finally {
				lease.signalTransportUsed();
			}
			selected.awaitCapacity(control, selected.startBorrowing(System::nanoTime), () -> { });
			assertAcquiredFrom(selected, busy);
		} finally {
			batch.shutdownConnectionPools(busy).get(5, SECONDS);
		}
	}

	@Test
	void expiredBorrowerSkipsAnotherProviderCheck() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var member = session();
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
			 var checks = mockStatic(MailTransportLifecycleResolver.class)) {
			batch.registerToCluster(configuration(), cluster, member, mock(SendingAllowance.class));
			final var selected = batch.selectTransport(cluster, member, true, null);
			final var time = new AtomicLong();
			final var budget = selected.startBorrowing(time::get);
			time.set(budget.remainingNanos());
			assertThatThrownBy(() -> selected.awaitCapacity(control, budget, () -> {
				throw new AssertionError("A spent budget cannot start another wait");
			})).isInstanceOf(BatchTransportException.class).hasRootCauseInstanceOf(TimeoutException.class);
			checks.verifyNoInteractions();
		} finally {
			batch.shutdownConnectionPools(member).get(5, SECONDS);
		}
	}

	@Test
	void borrowingLimitComesFromTheFirstRegistrationEvenWhenAnotherMemberIsSelected() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var first = session();
		final var later = session();
		final var settings = configuration();
		when(settings.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofSeconds(6));
		batch.registerToCluster(settings, cluster, first, mock(SendingAllowance.class));
		try {
			batch.registerToCluster(configuration(), cluster, later, mock(SendingAllowance.class));
			final var selected = batch.selectTransport(cluster, later, true, null);
			assertThat(selected.getSession()).isSameAs(later);
			assertThat(selected.startBorrowing(() -> 0).remainingNanos()).isEqualTo(SECONDS.toNanos(6));
			verify(later, never()).getTransport();
		} finally {
			batch.shutdownConnectionPools(first).get(5, SECONDS);
			batch.shutdownConnectionPools(later).get(5, SECONDS);
		}
	}

	@Test
	void aBusyMemberExcludedDuringTheWaitCannotBeMistakenForTheChoice() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var busy = session();
		final var permitted = new AtomicBoolean(true);
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), cluster, busy, mock(SendingAllowance.class));
			final var signal = batch.poolEligibilitySignal(cluster);
			final var lease = batch.acquireTransport(cluster, busy, true, null);
			try {
				final var result = batch.selectTransportCandidates(cluster, control, member -> permitted.get(), () -> {
					permitted.set(false);
					signal.run();
				}, 0);
				assertThat(permitted).isFalse();
				assertThat(result.members).hasSize(1);
				assertThat(result.chosen).isNull();
			} finally {
				lease.signalTransportUsed();
			}
		} finally {
			batch.shutdownConnectionPools(busy).get(5, SECONDS);
		}
	}

	@Test
	void anExcludedGroupReturnsItsMembersWithoutTakingATurnOrRenewingTheBudget() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var first = session();
		final var second = session();
		final var one = new PoolConnectionObserver() { };
		final var two = new PoolConnectionObserver() { };
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), cluster, first, mock(SendingAllowance.class), one);
			batch.registerToCluster(configuration(), cluster, second, mock(SendingAllowance.class), two);
			final var excluded = batch.selectTransportCandidates(cluster, control, member -> false, null, 0);
			assertThat(excluded.chosen).isNull();
			assertThat(excluded.members).extracting(SelectedPoolTransport::getConnectionObserver).containsExactlyInAnyOrder(one, two);
			final var selected = batch.selectTransportCandidates(cluster, control, member -> true, null, 0);
			assertThat(selected.chosen.getConnectionObserver()).isSameAs(one);
			assertThatThrownBy(() -> batch.selectTransportCandidates(cluster, control, member -> member == two, null, SECONDS.toNanos(1)))
					.isInstanceOfSatisfying(BatchTransportException.class, failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
			verify(first, never()).getTransport();
			verify(second, never()).getTransport();
		} finally {
			batch.shutdownConnectionPools(first).get(5, SECONDS);
			batch.shutdownConnectionPools(second).get(5, SECONDS);
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void losingTheChosenRegistrationBeforeBindingCannotPromoteAnAlternative() throws Exception {
		final var batch = new BatchSupport();
		final var cluster = UUID.randomUUID();
		final var chosen = session();
		final var other = session();
		try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), cluster, chosen, mock(SendingAllowance.class));
			batch.registerToCluster(configuration(), cluster, other, mock(SendingAllowance.class));
			final Field field = BatchSupport.class.getDeclaredField("batchTransportEngine");
			field.setAccessible(true);
			final var engine = spy((BatchTransportEngine<UUID>) field.get(batch));
			field.set(batch, engine);
			doAnswer(call -> {
				final var selected = call.callRealMethod();
				batch.shutdownConnectionPools(chosen).get(5, SECONDS);
				batch.registerToCluster(configuration(), cluster, chosen, mock(SendingAllowance.class));
				return selected;
			}).when(engine).selectCandidates(eq(cluster), same(control), any(Predicate.class), isNull(), eq(0L));
			assertThatThrownBy(() -> batch.selectTransportCandidates(cluster, control, member -> true, null, 0))
					.isInstanceOfSatisfying(BatchTransportException.class, failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
			verify(chosen, never()).getTransport();
			verify(other, never()).getTransport();
		} finally {
			batch.shutdownConnectionPools(chosen).get(5, SECONDS);
			batch.shutdownConnectionPools(other).get(5, SECONDS);
		}
	}

	@Test
	void memberJoiningDuringDeadlineValidationMustAlsoSupportAbort() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session first = session();
		final Session joining = session();
		final var rejected = new IllegalArgumentException("The joining member does not support abort");
		final var installed = new AtomicBoolean();
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
			 var checks = mockStatic(MailTransportLifecycleResolver.class)) {
			batch.registerToCluster(configuration(), cluster, first, mock(SendingAllowance.class));
			checks.when(() -> MailTransportLifecycleResolver.requireAbortSupport(first)).thenAnswer(call -> {
				if (installed.compareAndSet(false, true)) {
					batch.registerToCluster(configuration(), cluster, joining, mock(SendingAllowance.class));
				}
				return null;
			});
			checks.when(() -> MailTransportLifecycleResolver.requireAbortSupport(joining)).thenThrow(rejected);
			assertThatThrownBy(() -> batch.selectTransport(cluster, first, true, control)).isSameAs(rejected);
			assertThat(batch.poolMembers(cluster).keySet()).containsExactlyInAnyOrder(first, joining);
		} finally {
			batch.shutdownConnectionPools(first).get(5, SECONDS);
			batch.shutdownConnectionPools(joining).get(5, SECONDS);
		}
	}

	@Test
	void retiringAndReusingTheSameSessionRequiresANewDeadlineCheck() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session member = session();
		final var generations = new AtomicInteger();
		final var unsupported = new IllegalArgumentException("The replacement has no abort support");
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
			 var checks = mockStatic(MailTransportLifecycleResolver.class)) {
			batch.registerToCluster(configuration(), cluster, member, mock(SendingAllowance.class));
			checks.when(() -> MailTransportLifecycleResolver.requireAbortSupport(member)).thenAnswer(call -> {
				if (generations.incrementAndGet() > 1) {
					throw unsupported;
				}
				batch.shutdownConnectionPools(member).get(5, SECONDS);
				batch.registerToCluster(configuration(), cluster, member, mock(SendingAllowance.class));
				return null;
			});
			assertThatThrownBy(() -> batch.selectTransport(cluster, member, true, control)).isSameAs(unsupported);
			assertThat(generations).hasValue(2);
		} finally {
			batch.shutdownConnectionPools(member).get(5, SECONDS);
		}
	}

	@Test
	void checkingANewMemberOfATimedClusterDoesNotBlockAnotherCluster() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID timed = UUID.randomUUID();
		final UUID other = UUID.randomUUID();
		final Session first = session();
		final Session ready = session();
		final Session joining = session();
		final var refused = new IllegalArgumentException("No abort support");
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
			 var checks = mockStatic(MailTransportLifecycleResolver.class)) {
			batch.registerToCluster(configuration(), timed, first, mock(SendingAllowance.class));
			batch.registerToCluster(configuration(), other, ready, mock(SendingAllowance.class));
			batch.selectTransport(timed, first, true, control);
			checks.when(() -> MailTransportLifecycleResolver.requireAbortSupport(joining)).thenAnswer(call -> {
				final var selected = CompletableFuture.supplyAsync(() -> batch.selectTransport(other, ready, true, null));
				assertThat(selected.get(2, SECONDS).getSession()).isSameAs(ready);
				throw refused;
			});
			assertThatThrownBy(() -> batch.registerToCluster(configuration(), timed, joining, mock(SendingAllowance.class)))
					.isSameAs(refused);
			assertThat(batch.poolMembers(timed).keySet()).containsExactly(first);
		} finally {
			batch.shutdownConnectionPools(first).get(5, SECONDS);
			batch.shutdownConnectionPools(ready).get(5, SECONDS);
		}
	}

	@Test
	void aSlowDeadlineCheckCannotHoldUpSelectionInAnUnrelatedCluster() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID slowCluster = UUID.randomUUID();
		final UUID readyCluster = UUID.randomUUID();
		final Session slow = session();
		final Session ready = session();
		final CountDownLatch checking = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), slowCluster, slow, mock(SendingAllowance.class));
			batch.registerToCluster(configuration(), readyCluster, ready, mock(SendingAllowance.class));
			doAnswer(call -> {
				checking.countDown();
				assertThat(release.await(10, SECONDS)).isTrue();
				throw new NoSuchProviderException("No timeout support");
			}).when(slow).getTransport();
			final var slowSelection = CompletableFuture.runAsync(() -> batch.selectTransport(slowCluster, slow, true, control));
			try {
				assertThat(checking.await(5, SECONDS)).isTrue();
				final var available = CompletableFuture.supplyAsync(() -> batch.selectTransport(readyCluster, ready, true, null));
				assertThat(available.get(2, SECONDS).getSession()).isSameAs(ready);
			} finally {
				release.countDown();
			}
			assertThatThrownBy(() -> slowSelection.get(5, SECONDS)).hasRootCauseInstanceOf(NoSuchProviderException.class);
			verify(ready, never()).getTransport();
		} finally {
			release.countDown();
			batch.shutdownConnectionPools(slow).get(5, SECONDS);
			batch.shutdownConnectionPools(ready).get(5, SECONDS);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	@SuppressWarnings("unchecked")
	void selectionRejectsChangedOwnershipButNotAnUnrelatedRegistration(final boolean replaceSelected) throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session selectedSession = session();
		final Session otherSession = session();
		final SendingAllowance original = mock(SendingAllowance.class);
		final SendingAllowance replacement = mock(SendingAllowance.class);
		try {
			batch.registerToCluster(configuration(), cluster, selectedSession, original);
			final Field engineField = BatchSupport.class.getDeclaredField("batchTransportEngine");
			engineField.setAccessible(true);
			final BatchTransportEngine<UUID> engine = spy((BatchTransportEngine<UUID>) engineField.get(batch));
			engineField.set(batch, engine);
			doAnswer(invocation -> {
				if (replaceSelected) {
					batch.shutdownConnectionPools(selectedSession).get(5, SECONDS);
					batch.registerToCluster(configuration(), cluster, selectedSession, replacement);
				} else {
					batch.registerToCluster(configuration(), cluster, otherSession, replacement);
				}
				return invocation.callRealMethod();
			}).when(engine).select(cluster, selectedSession, null, null);
			if (replaceSelected) {
				assertThatThrownBy(() -> batch.selectTransport(cluster, selectedSession, true, null))
						.isInstanceOfSatisfying(BatchTransportException.class, failure -> {
							assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY);
							assertThat(failure.getSubmissionReceipt()).isEmpty();
							assertThat(failure).hasMessageContaining("closed or was replaced")
									.hasMessageContaining("No email was submitted").hasMessageContaining("Keep participating Mailers open");
						});
			} else {
				assertThat(batch.selectTransport(cluster, selectedSession, true, null).getSendingAllowance()).isSameAs(original);
			}
			verify(selectedSession, never()).getTransport();
		} finally {
			batch.shutdownConnectionPools(selectedSession).get(5, SECONDS);
			batch.shutdownConnectionPools(otherSession).get(5, SECONDS);
		}
	}

	@Test
	void sessionLimitsStayIndependentAndStaleSelectionsCannotRevive() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID firstCluster = UUID.randomUUID();
		final UUID secondCluster = UUID.randomUUID();
		final Session session = session();
		final SendingAllowance first = mock(SendingAllowance.class);
		final SendingAllowance second = mock(SendingAllowance.class);
		when(first.isEnabled()).thenReturn(true);
		try {
			batch.registerToCluster(configuration(), firstCluster, session, first);
			batch.registerToCluster(configuration(), secondCluster, session, second);
			final SelectedPoolTransport selected = batch.selectTransport(firstCluster, session, true, null);
			assertThat(selected.isCurrent()).isTrue();
			assertThat(selected.getSendingAllowance()).isSameAs(first);
			assertThat(batch.selectTransport(secondCluster, session, true, null).getSendingAllowance()).isSameAs(second);
			assertThatThrownBy(() -> batch.registerToCluster(configuration(), firstCluster, session, second))
					.hasMessageContaining("Reuse the Mailer").hasMessageContaining("separate Session");
			assertThat(batch.selectTransport(firstCluster, session, true, null).getSendingAllowance()).isSameAs(first);
			batch.shutdownConnectionPools(session).get(5, SECONDS);
			assertThatThrownBy(() -> selected.acquireTransport(null)).isInstanceOf(BatchTransportException.class);
			batch.registerToCluster(configuration(), firstCluster, session, second);
			assertThat(selected.isCurrent()).isFalse();
			assertThat(selected.hasCapacity()).isFalse();
			assertThat(selected.getSendingAllowance()).isSameAs(first);
			assertThatThrownBy(() -> selected.acquireTransport(null)).isInstanceOf(BatchTransportException.class);
			verify(session, never()).getTransport();
			final SelectedPoolTransport replacement = batch.selectTransport(firstCluster, session, true, null);
			assertThat(replacement.isCurrent()).isTrue();
			assertThat(replacement.getSendingAllowance()).isSameAs(second);
			assertAcquiredFrom(replacement, session);
		} finally {
			batch.shutdownConnectionPools(session).get(5, SECONDS);
		}
	}

	@Test
	void selectedConfigurationIsKnownBeforeAnyTransportIsCreated() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session first = session();
		final Session second = session();
		try {
			batch.registerToCluster(configuration(), cluster, first, mock(SendingAllowance.class));
			batch.registerToCluster(configuration(), cluster, second, mock(SendingAllowance.class));
			final SelectedPoolTransport one = batch.selectTransport(cluster, first, false, null);
			final SelectedPoolTransport two = batch.selectTransport(cluster, first, false, null);
			assertThat(one.getSession()).isSameAs(first);
			assertThat(two.getSession()).isSameAs(second);
			verify(first, never()).getTransport();
			verify(second, never()).getTransport();
			// Admission can finish in the opposite order without selecting either destination again.
			assertAcquiredFrom(two, second);
			assertAcquiredFrom(one, first);
			assertThat(batch.selectTransport(cluster, first, false, null).getSession()).isSameAs(first);
		} finally {
			batch.shutdownConnectionPools(first).get(5, SECONDS);
			batch.shutdownConnectionPools(second).get(5, SECONDS);
		}
	}

	@Test
	void cancellationBetweenSelectionAndClaimCreatesNothing() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session session = session();
		try (MailSendControl control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			batch.registerToCluster(configuration(), cluster, session, mock(SendingAllowance.class));
			final SelectedPoolTransport selected = batch.selectTransport(cluster, session, true, control);
			control.requestCancellation();
			assertThatThrownBy(() -> selected.acquireTransport(control)).isInstanceOf(MailSendCancelledException.class);
			verify(session, never()).getTransport();
			assertAcquiredFrom(selected, session);
		} finally {
			batch.shutdownConnectionPools(session).get(5, SECONDS);
		}
	}

	private static void assertAcquiredFrom(final SelectedPoolTransport selected, final Session expected) {
		final LifecycleDelegatingTransport lease = selected.acquireTransport(null);
		try {
			assertThat(lease.getSessionUsedToObtainTransport()).isSameAs(expected);
		} finally {
			lease.signalTransportUsed();
		}
	}

	private static Session session() throws Exception {
		final Session session = mock(Session.class);
		final Transport transport = mock(Transport.class);
		when(session.getProperties()).thenReturn(new Properties());
		when(session.getTransport()).thenReturn(transport);
		when(transport.isConnected()).thenReturn(true);
		return session;
	}

	private static OperationalConfig configuration() {
		final OperationalConfig config = mock(OperationalConfig.class);
		when(config.getConnectionPoolMaxSize()).thenReturn(1);
		when(config.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofMillis(1000));
		when(config.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMillis(60000));
		when(config.getConnectionPoolExpireAfterCreation()).thenReturn(null);
		when(config.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
		when(config.getConnectionPoolClusterConfigs()).thenReturn(Collections.emptyMap());
		return config;
	}
}
