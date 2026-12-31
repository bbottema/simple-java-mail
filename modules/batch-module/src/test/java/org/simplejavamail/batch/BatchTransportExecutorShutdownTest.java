package org.simplejavamail.batch;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.internal.batchsupport.BatchTransportEngine;
import org.simplejavamail.internal.batchsupport.concurrent.NonJvmBlockingThreadPoolExecutor;
import org.simplejavamail.smtpconnectionpool.SmtpTransportLease;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BatchTransportExecutorShutdownTest {

	@Test
	void theLauncherCanObserveShutdownButCannotWaitForItsOwnWorker() throws Exception {
		final var configuration = BatchTransportPoolConfiguration.builder().withCorePoolSize(0).withMaxPoolSize(1).build();
		final AtomicReference<BatchTransportExecutor<String>> owner = new AtomicReference<>();
		final AtomicReference<CompletableFuture<Void>> nested = new AtomicReference<>();
		final AtomicReference<Throwable> refused = new AtomicReference<>();
		try (var independent = BatchTransportExecutor.<String>builder().withCorePoolSize(0).build()) {
			final var pool = new BatchTransportExecutor<String>(configuration, Map.of(), null, 1, 0, task -> {
				// Thread construction may run user code before Thread.start can launch cleanup.
				nested.set(owner.get().shutdown());
				independent.close();
				refused.set(catchThrowable(owner.get()::close));
				new Thread(null, task, "standalone cleanup", 0, false).start();
			});
			owner.set(pool);
			onBoundedCaller(() -> {
				pool.shutdown().get(2, SECONDS);
				pool.close();
				return null;
			});
			assertThat(refused.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("shutdown()");
			nested.get().get(2, SECONDS);
			assertThat(independent.isShutdown()).isTrue();
		}
	}

	@Test
	void publicationCannotWaitForCleanupThatNeedsItsRegistrationMonitor() throws Exception {
		final TestSession fixture = new TestSession();
		final CompletableFuture<Throwable> result = new CompletableFuture<>();
		final AtomicBoolean publishing = new AtomicBoolean();
		try (var facade = BatchTransportExecutor.<Object>builder().withCorePoolSize(0).build()) {
			// Preflight closes its disconnected transport before publication enters the lifecycle monitor.
			doAnswer(call -> { publishing.set(true); return null; }).when(fixture.probe).close();
			final Object key = new Object() {
				@Override public int hashCode() {
					if (publishing.compareAndSet(true, false)) {
						result.complete(catchThrowable(facade::close));
					}
					return 17;
				}
			};
			onBoundedCaller(() -> facade.registerSession(key, fixture.session));
			assertThat(result.get(2, SECONDS)).isInstanceOf(IllegalStateException.class).hasMessageContaining("shutdown()");
			assertThat(facade.isShutdown()).isFalse();
		}
	}

	@Test
	void publicationCannotInheritApplicationContextWhileCreatingPoolWorkers() throws Exception {
		final TestSession first = new TestSession();
		final TestSession second = new TestSession();
		final InheritableThreadLocal<String> context = new InheritableThreadLocal<>() {
			@Override protected String childValue(final String parent) {
				throw new IllegalStateException("application code inside pool publication");
			}
		};
		try (var pool = builder().build()) {
			// Prime provider discovery before exercising only registration and pool startup.
			pool.registerSession("cluster", first.session);
			context.set("application");
			try {
				pool.registerSession("cluster", second.session);
			} finally {
				context.remove();
			}
			final Session selected = pool.execute("cluster", second.session, (session, transport) -> session);
			assertThat(selected).isSameAs(second.session);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void providerCloseCannotStartAnotherFacadeShutdownEvenDuringForce(final boolean force) throws Exception {
		final TestSession fixture = new TestSession();
		final CompletableFuture<Throwable> caught = new CompletableFuture<>();
		final CountDownLatch running = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		try (var target = builder().build();
		     var source = builder().build().registerSession("cluster", fixture.session)) {
			doAnswer(call -> {
				caught.complete(catchThrowable(target::close));
				return null;
			}).when(fixture.transport).close();
			final var operation = source.submit("cluster", (session, transport) -> {
				running.countDown();
				finish.await(5, SECONDS);
				return "done";
			});
			try {
				assertThat(running.await(5, SECONDS)).isTrue();
				if (force) {
					source.shutdownNow();
				} else {
					finish.countDown();
					operation.get(5, SECONDS);
					source.shutdown();
				}
				assertThat(caught.get(5, SECONDS)).isInstanceOf(IllegalStateException.class).hasMessageContaining("shutdown()");
				assertThat(target.isShutdown()).isFalse();
			} finally {
				finish.countDown();
			}
		}
	}

	@Test
	void latePoolCallbackSeesTheOriginalCompletedFailure() throws Exception {
		final TestSession fixture = new TestSession();
		final AssertionError failure = new AssertionError("executor shutdown");
		final CompletableFuture<Throwable> result = new CompletableFuture<>();
		try (var source = builder().build().registerSession("cluster", fixture.session);
		     var owned = mockConstruction(NonJvmBlockingThreadPoolExecutor.class, (executor, ignored) ->
				     doThrow(failure).when(executor).shutdown())) {
			final var target = builder().build();
			final Throwable reported = catchThrowable(() -> target.shutdown().get(5, SECONDS));
			assertThat(reported).hasRootCause(failure);
			doAnswer(call -> {
				result.complete(catchThrowable(target::close));
				return null;
			}).when(fixture.transport).connect();
			source.execute("cluster", (session, transport) -> null);
			assertThat(result.get(5, SECONDS)).isSameAs(reported.getCause());
		}
	}

	private enum ViewMutation { COMPLETE, FAIL, CANCEL, TIME_OUT, COMPLETE_ON_TIMEOUT, OBTRUDE_VALUE, OBTRUDE_FAILURE }

	private enum ExecutionMode { OWNED, SUPPLIED, DIRECT }

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void handoffCannotWaitForTheWorkItHasYetToSubmit(final boolean reject) throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService supplied = mock(ExecutorService.class);
		final var rejection = new RejectedExecutionException("deliberate rejection after checking the guard");
		final var pool = builder().withExecutorService(supplied).build().registerSession("cluster", session.session);
		doAnswer(invocation -> {
			assertSelfCloseRejected(pool);
			assertThat(pool.isShutdown()).isFalse();
			if (reject) {
				throw rejection;
			}
			invocation.<Runnable>getArgument(0).run();
			return null;
		}).when(supplied).execute(any(Runnable.class));
		try {
			onBoundedCaller(() -> {
				final var work = pool.submit("cluster", (selected, transport) -> "finished");
				if (reject) {
					assertThat(catchThrowable(() -> work.get(2, SECONDS))).hasRootCause(rejection);
				} else {
					assertThat(work.get(2, SECONDS)).isEqualTo("finished");
				}
				pool.close();
				return null;
			});
			verify(supplied, never()).shutdown();
			verify(supplied, never()).shutdownNow();
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void executorCanCloseAfterItsInlineOperationHasLeft() throws Exception {
		final CompletableFuture<Throwable> closeResult = new CompletableFuture<>();
		final TestSession session = new TestSession();
		final ExecutorService supplied = mock(ExecutorService.class);
		try (var pool = builder().withExecutorService(supplied).build().registerSession("cluster", session.session)) {
			doAnswer(invocation -> {
				invocation.<Runnable>getArgument(0).run();
				// Throwing from execute() here would look like a scheduling failure after pickup.
				closeResult.complete(catchThrowable(pool::close));
				return null;
			}).when(supplied).execute(any(Runnable.class));
			assertThat(onBoundedCaller(() -> pool.submit("cluster", (selected, transport) -> "finished").get(2, SECONDS)))
					.isEqualTo("finished");
			assertThat(closeResult).isCompletedWithValue(null);
			assertThat(pool.isShutdown()).isTrue();
		}
	}

	@Test
	void executorThrowingAfterPickupCannotReplaceTheCallbackResult() throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService worker = Executors.newSingleThreadExecutor();
		final ExecutorService supplied = mock(ExecutorService.class);
		final CountDownLatch started = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		doAnswer(invocation -> {
			worker.execute(invocation.getArgument(0));
			assertThat(started.await(5, SECONDS)).isTrue();
			throw new RejectedExecutionException("deliberate rejection after pickup");
		}).when(supplied).execute(any(Runnable.class));
		try (var pool = builder().withExecutorService(supplied).build().registerSession("cluster", session.session)) {
			try {
				final var work = pool.submit("cluster", (selected, transport) -> {
					started.countDown();
					assertThat(release.await(5, SECONDS)).isTrue();
					return "accepted result";
				});
				assertThat(work).isNotDone();
				final var closing = pool.shutdown();
				assertThat(closing).isNotDone();
				release.countDown();
				assertThat(work.get(5, SECONDS)).isEqualTo("accepted result");
				closing.get(5, SECONDS);
			} finally {
				release.countDown();
			}
		} finally {
			worker.shutdownNow();
			assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
		}
	}

	@Test
	void closingDuringProviderInspectionRefusesTheUnpublishedRegistration() throws Exception {
		final TestSession session = new TestSession();
		final Transport probe = session.probe;
		try (var pool = builder().build()) {
			doAnswer(invocation -> {
				pool.close();
				return null;
			}).when(probe).close();
			final Throwable failure = onBoundedCaller(() -> catchThrowable(() -> pool.registerSession("cluster", session.session)));
			assertThat(failure).isInstanceOf(BatchTransportException.class).hasMessageContaining("after shutdown has begun");
			assertThat(pool.shutdown()).isCompletedWithValue(null);
			verify(probe).close();
			verify(session.transport, never()).connect();
		}
	}

	@Test
	void unrelatedSendsAndShutdownCanFinishWhileProviderInspectionIsPaused() throws Exception {
		final TestSession registered = new TestSession();
		final TestSession inspecting = new TestSession();
		final ExecutorService registrationCaller = Executors.newSingleThreadExecutor();
		final CountDownLatch inspectingProvider = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		try (var pool = builder().build().registerSession("cluster", registered.session)) {
			doAnswer(invocation -> {
				inspectingProvider.countDown();
				assertThat(release.await(5, SECONDS)).isTrue();
				return null;
			}).when(inspecting.probe).close();
			try {
				final Future<Throwable> registration = registrationCaller.submit(
						() -> catchThrowable(() -> pool.registerSession("cluster", inspecting.session)));
				assertThat(inspectingProvider.await(5, SECONDS)).isTrue();
				onBoundedCaller(() -> {
					final Session selectedSession = pool.execute("cluster", registered.session, (selected, transport) -> selected);
					assertThat(selectedSession).isSameAs(registered.session);
					pool.shutdown().get(2, SECONDS);
					assertThat(registration.isDone()).isFalse();
					return null;
				});
				release.countDown();
				assertThat(registration.get(5, SECONDS)).isInstanceOf(BatchTransportException.class)
						.hasMessageContaining("after shutdown has begun");
				verify(inspecting.session).getTransport();
			} finally {
				release.countDown();
			}
		} finally {
			registrationCaller.shutdownNow();
			assertThat(registrationCaller.awaitTermination(5, SECONDS)).isTrue();
		}
	}

	@Test
	void shutdownDoesNotCopyInheritableApplicationState() throws Exception {
		final TestSession session = new TestSession();
		final var context = new InheritableThreadLocal<String>() {
			@Override
			protected String childValue(final String parentValue) {
				throw new IllegalStateException("application thread context copy failed");
			}
		};
		final var pool = builder().build().registerSession("cluster", session.session);
		pool.execute("cluster", (selected, transport) -> null);
		try {
			context.set("application context");
			pool.shutdown().get(5, SECONDS);
			assertThat(context.get()).isEqualTo("application context");
		} finally {
			context.remove();
			if (!pool.isShutdown()) {
				pool.shutdownNow().get(5, SECONDS);
			}
		}
		verify(session.transport).close();
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedWorkerStartFailsEveryCurrentViewAndALaterCallCanFinishCleanup(final boolean forceFirst) throws Exception {
		final TestSession session = new TestSession();
		final CountDownLatch starting = new CountDownLatch(1);
		final CountDownLatch failStart = new CountDownLatch(1);
		final AtomicInteger starts = new AtomicInteger();
		final AssertionError startupFailure = new AssertionError("cleanup thread could not start");
		final ExecutorService caller = Executors.newSingleThreadExecutor();
		final var configuration = BatchTransportPoolConfiguration.builder().withCorePoolSize(0).withMaxPoolSize(1).build();
		final var pool = new BatchTransportExecutor<String>(configuration, Map.of(), null, 1, 0,
				task -> {
					if (starts.incrementAndGet() == 1) {
						starting.countDown();
						try {
							assertThat(failStart.await(5, SECONDS)).isTrue();
						} catch (InterruptedException interrupted) {
							Thread.currentThread().interrupt();
							throw new AssertionError(interrupted);
						}
						throw startupFailure;
					}
					final Thread worker = new Thread(null, task, "batch cleanup test", 0, false);
					worker.start();
				});
		pool.registerSession("cluster", session.session);
		pool.submit("cluster", (selected, transport) -> null).get(5, SECONDS);
		try {
			final var initiator = caller.submit(() -> forceFirst ? pool.shutdownNow() : pool.shutdown());
			assertThat(starting.await(5, SECONDS)).isTrue();
			assertThat(pool.isShutdown()).isTrue();
			final var concurrent = pool.shutdown();
			final var forced = pool.shutdownNow();
			assertThat(concurrent).isNotDone().isNotSameAs(forced);
			failStart.countDown();
			final var first = initiator.get(5, SECONDS);
			final Throwable failure = catchThrowable(() -> first.get(5, SECONDS));
			assertThat(failure).hasCauseInstanceOf(BatchTransportException.class).hasRootCause(startupFailure);
			assertThat(((BatchTransportException) failure.getCause()).getKind()).isEqualTo(MailFailureKind.CLEANUP);
			for (final CompletableFuture<Void> view : List.of(concurrent, forced)) {
				assertThat(catchThrowable(() -> view.get(5, SECONDS))).hasCause(failure.getCause());
			}
			assertThat(starts).hasValue(1);
			assertThatThrownBy(() -> pool.submit("cluster", (selected, transport) -> null))
					.isInstanceOf(BatchTransportException.class).hasMessageContaining("after shutdown");
			verify(session.transport, never()).close();

			// A failed attempt is observable by its original callers. The facade itself still owes cleanup.
			try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
				assertThatThrownBy(pool::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("shutdown()");
			}
			assertThat(starts).hasValue(1);
			pool.shutdown().get(5, SECONDS);
			pool.close();
			assertThat(starts).hasValue(2);
			assertThat(first).hasFailedWithThrowableThat().isSameAs(failure.getCause());
			verify(session.transport).close();
		} finally {
			failStart.countDown();
			caller.shutdownNow();
			assertThat(caller.awaitTermination(5, SECONDS)).isTrue();
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	@SuppressWarnings("rawtypes")
	void anEscalationInProgressKeepsCleanupFromFinishingEvenIfTheWorkerIsRetried() throws Exception {
		final CountDownLatch forcing = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final ExecutorService caller = Executors.newSingleThreadExecutor();
		final AtomicInteger starts = new AtomicInteger();
		final var startupFailure = new AssertionError("cleanup worker could not start");
		final var configuration = BatchTransportPoolConfiguration.builder().withCorePoolSize(0).build();
		try (MockedConstruction<BatchTransportEngine> engines = mockConstruction(BatchTransportEngine.class, (engine, ignored) -> {
			doAnswer(invocation -> {
				forcing.countDown();
				assertThat(release.await(5, SECONDS)).isTrue();
				return null;
			}).when(engine).stopClaimsAndInvalidateActiveLeases();
			when(engine.shutdown()).thenReturn(CompletableFuture.completedFuture(null));
		}); var pool = new BatchTransportExecutor<String>(configuration, Map.of(), caller, 1, 0,
				task -> {
					if (starts.incrementAndGet() == 1) {
						throw startupFailure;
					}
					final Thread worker = new Thread(null, task, "batch cleanup test", 0, false);
					worker.start();
				})) {
			assertThat(catchThrowable(() -> pool.shutdown().get(5, SECONDS))).hasRootCause(startupFailure);
			final var forced = caller.submit(pool::shutdownNow);
			try {
				assertThat(forcing.await(5, SECONDS)).isTrue();
				assertThat(pool.shutdown()).isNotDone();
			} finally {
				release.countDown();
			}
			forced.get(5, SECONDS).get(5, SECONDS);
			verify(engines.constructed().get(0)).shutdown();
			assertThat(caller.isShutdown()).isFalse();
		} finally {
			release.countDown();
			caller.shutdownNow();
			assertThat(caller.awaitTermination(5, SECONDS)).isTrue();
		}
	}

	@Test
	void forceDuringFinalDisposalJoinsCleanupWithoutStoppingWorkersAgain() throws Exception {
		final TestSession session = new TestSession();
		final CountDownLatch disposing = new CountDownLatch(1);
		final CountDownLatch finishDisposal = new CountDownLatch(1);
		try (var owned = mockConstruction(NonJvmBlockingThreadPoolExecutor.class, (executor, ignored) ->
				when(executor.awaitTermination(Long.MAX_VALUE, NANOSECONDS)).thenReturn(true));
		     var pool = builder().build().registerSession("cluster", session.session)) {
			pool.execute("cluster", (selected, transport) -> null);
			doAnswer(call -> {
				disposing.countDown();
				assertThat(finishDisposal.await(5, SECONDS)).isTrue();
				return null;
			}).when(session.transport).close();

			final var graceful = pool.shutdown();
			final CompletableFuture<Void> forced;
			try {
				assertThat(disposing.await(5, SECONDS)).isTrue();
				forced = pool.shutdownNow();
				assertThat(forced).isNotSameAs(graceful).isNotDone();
				assertThat(graceful).isNotDone();
			} finally {
				finishDisposal.countDown();
			}
			graceful.get(5, SECONDS);
			forced.get(5, SECONDS);
			verify(owned.constructed().get(0)).shutdown();
			verify(owned.constructed().get(0), never()).shutdownNow();
		}
	}

	@Test
	void forceStillInterruptsAnInlineContinuationAfterTheOperationResultIsAvailable() throws Exception {
		final TestSession session = new TestSession();
		final CountDownLatch returnResult = new CountDownLatch(1);
		final CountDownLatch continuing = new CountDownLatch(1);
		final CountDownLatch finishContinuation = new CountDownLatch(1);
		try (var pool = builder().build().registerSession("cluster", session.session)) {
			final var operation = pool.submit("cluster", (selected, transport) -> {
				assertThat(returnResult.await(5, SECONDS)).isTrue();
				return "sent";
			});
			final var interrupted = operation.thenApply(result -> {
				continuing.countDown();
				try {
					assertThat(finishContinuation.await(5, SECONDS)).isTrue();
					return Thread.currentThread().isInterrupted();
				} catch (InterruptedException stopped) {
					return true;
				}
			});
			returnResult.countDown();
			final var graceful = pool.shutdown();
			final CompletableFuture<Void> forced;
			try {
				assertThat(continuing.await(5, SECONDS)).isTrue();
				assertThat(operation).isCompletedWithValue("sent");
				assertThat(graceful).isNotDone();
				forced = pool.shutdownNow();
			} finally {
				finishContinuation.countDown();
			}
			assertThat(interrupted.get(5, SECONDS)).isTrue();
			graceful.get(5, SECONDS);
			forced.get(5, SECONDS);
		}
	}

	@Test
	void aShutdownEffectErrorSettlesTheFutureAndStillClosesThePool() throws Exception {
		final AssertionError failure = new AssertionError("owned executor failed during shutdown");
		final TestSession session = new TestSession();
		try (var owned = mockConstruction(NonJvmBlockingThreadPoolExecutor.class, (executor, ignored) ->
				doThrow(failure).when(executor).shutdown())) {
			final var pool = builder().build().registerSession("cluster", session.session);
			pool.execute("cluster", (selected, transport) -> null);
			final Throwable reported = catchThrowable(() -> pool.shutdown().get(5, SECONDS));
			assertThat(reported).hasCauseInstanceOf(BatchTransportException.class).hasRootCause(failure);
			assertThat(catchThrowable(pool::close)).isSameAs(reported.getCause());
			verify(owned.constructed().get(0)).shutdown();
			verify(session.transport).close();
		}
	}

	@Test
	void callerMutationCannotChangeAnotherShutdownViewOrReleaseBlockingClose() throws Exception {
		final TestSession session = new TestSession();
		final BatchTransportExecutor<String> pool = builder().build().registerSession("cluster", session.session);
		final CountDownLatch started = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final ExecutorService closingCaller = Executors.newSingleThreadExecutor();
		try {
			final CompletableFuture<String> operation = pool.submit("cluster", (selected, transport) -> {
				started.countDown();
				assertThat(release.await(5, SECONDS)).isTrue();
				return "finished";
			});
			assertThat(started.await(5, SECONDS)).isTrue();
			final CompletableFuture<Void> untouched = pool.shutdown();
			final List<CompletableFuture<Void>> subsequentViews = new ArrayList<>();
			for (final ViewMutation mutation : ViewMutation.values()) {
				final CompletableFuture<Void> changed = pool.shutdown();
				mutate(changed, mutation);

				assertThat(changed).isDone();
				assertThat(untouched).isNotDone().isNotSameAs(changed);
				final CompletableFuture<Void> subsequent = pool.shutdown();
				assertThat(subsequent).isNotDone().isNotSameAs(untouched).isNotSameAs(changed);
				subsequentViews.add(subsequent);
			}

			final CountDownLatch closeEntered = new CountDownLatch(1);
			final Future<?> close = closingCaller.submit(() -> {
				closeEntered.countDown();
				pool.close();
			});
			assertThat(closeEntered.await(5, SECONDS)).isTrue();
			assertThatThrownBy(() -> close.get(100, MILLISECONDS)).isInstanceOf(TimeoutException.class);
			verify(session.transport, never()).close();

			release.countDown();
			assertThat(operation.get(5, SECONDS)).isEqualTo("finished");
			untouched.get(5, SECONDS);
			CompletableFuture.allOf(subsequentViews.toArray(new CompletableFuture<?>[0])).get(5, SECONDS);
			close.get(5, SECONDS);
			final CompletableFuture<Void> afterCleanup = pool.shutdown();
			assertThat(afterCleanup).isCompletedWithValue(null);
			assertThat(subsequentViews).allSatisfy(view -> assertThat(afterCleanup).isNotSameAs(view));
			verify(session.transport).close();
		} finally {
			release.countDown();
			closingCaller.shutdownNow();
			assertThat(closingCaller.awaitTermination(5, SECONDS)).isTrue();
			final Throwable cleanup = catchThrowable(() -> pool.shutdownNow().get(5, SECONDS));
			assertThat(cleanup instanceof TimeoutException).isFalse();
		}
	}

	@Test
	@SuppressWarnings("rawtypes")
	void injectedCleanupFailureSurvivesCallerMutationAndIsReportedByAllUntouchedViewsAndClose() {
		final IOException cleanupFailure = new IOException("deliberate engine cleanup failure");
		final CompletableFuture<Void> engineCleanup = new CompletableFuture<>();
		// Inject at the engine boundary: individual transport-disposal failures are not whole-pool shutdown failures upstream.
		try (MockedConstruction<BatchTransportEngine> engines = mockConstruction(BatchTransportEngine.class,
				(engine, context) -> when(engine.shutdown()).thenReturn(engineCleanup))) {
			final BatchTransportExecutor<String> pool = builder().build();
			try {
				final CompletableFuture<Void> changed = pool.shutdown();
				final CompletableFuture<Void> untouched = pool.shutdown();
				assertThat(changed.complete(null)).isTrue();
				engineCleanup.completeExceptionally(cleanupFailure);

				final Throwable reported = catchThrowable(() -> untouched.get(5, SECONDS));
				assertThat(reported).isInstanceOf(ExecutionException.class).hasRootCause(cleanupFailure);
				assertThat(reported.getCause()).isInstanceOf(BatchTransportException.class).hasCause(cleanupFailure);
				assertThat(((BatchTransportException) reported.getCause()).getKind()).isEqualTo(MailFailureKind.CLEANUP);
				assertThat(catchThrowable(() -> pool.shutdown().get(5, SECONDS))).hasCause(reported.getCause());
				assertThat(catchThrowable(() -> pool.shutdownNow().get(5, SECONDS))).hasCause(reported.getCause());
				assertThat(catchThrowable(pool::close)).isSameAs(reported.getCause());
				assertThat(changed).isCompletedWithValue(null);
				verify(engines.constructed().get(0)).shutdown();
			} finally {
				engineCleanup.complete(null);
				// Cleanup is expected to fail, but it must still finish and terminate the owned executor.
				final Throwable cleanup = catchThrowable(() -> pool.shutdown().get(5, SECONDS));
				assertThat(cleanup instanceof TimeoutException).isFalse();
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void escalationDiscardsEveryLeaseBeforeTheCallbacksReturn(final boolean force) throws Exception {
		final var first = new TestSession();
		final var second = new TestSession();
		final var workers = Executors.newFixedThreadPool(2);
		final var pool = builder().withExecutorService(workers).build();
		final var entered = new CountDownLatch(2);
		final var release = new CountDownLatch(1);
		final var queuedRan = new AtomicBoolean();
		try {
			// Different clusters with colliding application keys.
			pool.registerSession("Aa", first.session).registerSession("BB", second.session);
			final BatchTransportOperation<Integer, Exception> hold = (session, transport) -> {
				entered.countDown();
				assertThat(release.await(8, SECONDS)).isTrue();
				return 42;
			};
			final var one = pool.submit("Aa", first.session, hold);
			final var two = pool.submit("BB", second.session, hold);
			assertThat(entered.await(5, SECONDS)).isTrue();
			final var queued = pool.submit("Aa", (session, transport) -> {
				queuedRan.set(true);
				return 17;
			});
			final var tracked = activeLeases(pool);
			final var leases = List.copyOf(tracked);
			assertThat(leases).extracting(SmtpTransportLease::getTransport)
					.containsExactlyInAnyOrder(first.transport, second.transport);
			final var graceful = pool.shutdown();
			assertThat(pool.shutdown().cancel(false)).isTrue();
			final var joined = force ? pool.shutdownNow() : pool.shutdown();
			assertThat(graceful).isNotDone();
			assertThat(joined).isNotDone();
			assertThat(leases).extracting(SmtpTransportLease::getState)
					.containsOnly(force ? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.ACTIVE);
			assertThat(tracked).hasSize(force ? 0 : 2);
			for (var result : List.of(one, two, queued)) {
				if (force) {
					assertThat(result).hasFailedWithThrowableThat().isInstanceOf(BatchTransportException.class);
				} else {
					assertThat(result).isNotDone();
				}
			}
			release.countDown();
			CompletableFuture.allOf(graceful, joined).get(5, SECONDS);
			if (!force) {
				assertThat(one).isCompletedWithValue(42);
				assertThat(two).isCompletedWithValue(42);
				assertThat(queued).isCompletedWithValue(17);
			}
			assertThat(queuedRan.get()).isEqualTo(!force);
			assertThat(tracked).isEmpty();
			assertThat(leases).extracting(SmtpTransportLease::getState)
					.containsOnly(force ? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.RELEASED);
			verify(first.transport).close();
			verify(second.transport).close();
			assertThat(workers.submit(() -> "still available").get(5, SECONDS)).isEqualTo("still available");
		} finally {
			release.countDown();
			workers.shutdownNow();
			assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	private enum Escalation { GRACEFUL, BEFORE_FIRST_RETURN, AFTER_FIRST_RETURN }

	@ParameterizedTest
	@CsvSource({"0, GRACEFUL", "1, GRACEFUL", "0, BEFORE_FIRST_RETURN", "1, BEFORE_FIRST_RETURN",
			"0, AFTER_FIRST_RETURN", "1, AFTER_FIRST_RETURN"})
	void returningOneCallbackKeepsItsSiblingAccepted(final int first, final Escalation escalation) throws Exception {
		final var sessions = List.of(new TestSession(), new TestSession());
		final var entered = new CountDownLatch(2);
		final var release = List.of(new CountDownLatch(1), new CountDownLatch(1));
		final var workers = Executors.newFixedThreadPool(2);
		final var pool = builder().withExecutorService(workers).build();
		final var results = new ArrayList<CompletableFuture<Integer>>();
		final int other = 1 - first;
		final boolean forceBoth = escalation == Escalation.BEFORE_FIRST_RETURN;
		try {
			for (int i = 0; i < sessions.size(); i++) {
				final var session = sessions.get(i).session;
				final var gate = release.get(i);
				final String key = "cluster-" + i;
				pool.registerSession(key, session);
				results.add(pool.submit(key, session, (selected, transport) -> {
					entered.countDown();
					gate.await();
					return 42;
				}));
			}
			assertThat(entered.await(5, SECONDS)).isTrue();
			final var tracked = activeLeases(pool);
			final var leases = sessions.stream().map(fixture -> tracked.stream()
					.filter(lease -> lease.getTransport() == fixture.transport).findFirst().orElseThrow()).collect(Collectors.toList());
			final var graceful = pool.shutdown();
			final var joined = forceBoth ? pool.shutdownNow() : pool.shutdown();
			assertThat(acceptedOperations(pool)).isEqualTo(2);
			assertThat(leases).extracting(SmtpTransportLease::getState)
					.containsOnly(forceBoth ? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.ACTIVE);

			release.get(first).countDown();
			// The other worker is still inside its callback. Only the returning worker can run this task.
			workers.submit(() -> { }).get(5, SECONDS);
			assertThat(acceptedOperations(pool)).as("one callback is still running").isOne();
			assertThat(graceful).isNotDone();
			assertThat(joined).isNotDone();
			assertThat(leases.get(first).getState()).isEqualTo(forceBoth
					? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.RELEASED);
			assertThat(leases.get(other).getState()).isEqualTo(forceBoth
					? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.ACTIVE);

			final var last = escalation == Escalation.AFTER_FIRST_RETURN ? pool.shutdownNow() : pool.shutdown();
			final boolean forced = escalation != Escalation.GRACEFUL;
			assertThat(acceptedOperations(pool)).as("invalidation cannot retire the callback").isOne();
			assertThat(last).isNotDone();
			assertThat(graceful).isNotDone();
			assertThat(joined).isNotDone();
			assertThat(leases.get(first).getState()).isEqualTo(forceBoth
					? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.RELEASED);
			assertThat(leases.get(other).getState()).isEqualTo(forced
					? SmtpTransportLease.State.INVALIDATED : SmtpTransportLease.State.ACTIVE);
			assertThat(tracked).hasSize(forced ? 0 : 1);
			if (forced) {
				assertThat(results.get(other)).hasFailedWithThrowableThat().isInstanceOf(BatchTransportException.class);
			} else {
				assertThat(results.get(other)).isNotDone();
			}

			release.get(other).countDown();
			CompletableFuture.allOf(graceful, joined, last).get(5, SECONDS);
			assertThat(acceptedOperations(pool)).isZero();
			assertThat(tracked).isEmpty();
			for (int i = 0; i < sessions.size(); i++) {
				if (forceBoth || (forced && i == other)) {
					assertThat(results.get(i)).hasFailedWithThrowableThat().isInstanceOf(BatchTransportException.class);
					assertThat(leases.get(i).getState()).isEqualTo(SmtpTransportLease.State.INVALIDATED);
				} else {
					assertThat(results.get(i)).isCompletedWithValue(42);
					assertThat(leases.get(i).getState()).isEqualTo(SmtpTransportLease.State.RELEASED);
				}
				verify(sessions.get(i).transport).close();
			}
		} finally {
			release.forEach(CountDownLatch::countDown);
			workers.shutdownNow();
			assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	// Cancellation can settle both futures before either callback leaves the executor.
	private static int acceptedOperations(final BatchTransportExecutor<?> pool) throws ReflectiveOperationException {
		final var monitor = BatchTransportExecutor.class.getDeclaredField("lifecycleMonitor");
		final var accepted = BatchTransportExecutor.class.getDeclaredField("acceptedOperations");
		monitor.setAccessible(true);
		accepted.setAccessible(true);
		synchronized (monitor.get(pool)) {
			return accepted.getInt(pool);
		}
	}

	// Eventual provider close alone cannot distinguish immediate invalidation from a normal handback.
	@SuppressWarnings("unchecked")
	private static Set<SmtpTransportLease> activeLeases(final BatchTransportExecutor<?> pool) throws ReflectiveOperationException {
		final var engine = BatchTransportExecutor.class.getDeclaredField("engine");
		engine.setAccessible(true);
		final var active = BatchTransportEngine.class.getDeclaredField("activeLeases");
		active.setAccessible(true);
		return (Set<SmtpTransportLease>) active.get(engine.get(pool));
	}

	@Test
	void forcedShutdownEscalatesGracefulShutdownAndPreservesBorrowedExecutorOwnership() throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService workers = Executors.newSingleThreadExecutor();
		final BatchTransportExecutor<String> pool = builder().withExecutorService(workers).build().registerSession("cluster", session.session);
		final CountDownLatch started = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final AtomicBoolean queuedRan = new AtomicBoolean();
		try {
			final CompletableFuture<Void> running = pool.submit("cluster", (selected, transport) -> {
				started.countDown();
				assertThat(release.await(5, SECONDS)).isTrue();
				return null;
			});
			assertThat(started.await(5, SECONDS)).isTrue();
			final CompletableFuture<Void> queued = pool.submit("cluster", (selected, transport) -> {
				queuedRan.set(true);
				return null;
			});
			final CompletableFuture<Void> graceful = pool.shutdown();
			final CompletableFuture<Void> forced = pool.shutdownNow();
			final CompletableFuture<Void> forcedAgain = pool.shutdownNow();
			assertThat(forced).isNotSameAs(graceful).isNotSameAs(forcedAgain).isNotDone();
			assertThat(graceful).isNotDone();
			assertThat(catchThrowable(() -> running.get(5, SECONDS))).hasCauseInstanceOf(BatchTransportException.class);
			assertThat(catchThrowable(() -> queued.get(5, SECONDS))).hasCauseInstanceOf(BatchTransportException.class);
			assertThat(workers.isShutdown()).isFalse();
			release.countDown();
			graceful.get(5, SECONDS);
			forced.get(5, SECONDS);
			forcedAgain.get(5, SECONDS);
			assertThat(workers.submit(() -> "caller-owned").get(5, SECONDS)).isEqualTo("caller-owned");
			assertThat(queuedRan).isFalse();
			verify(session.transport, atLeastOnce()).close();
		} finally {
			release.countDown();
			workers.shutdownNow();
			assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void synchronousExactSessionCallbackCannotCloseItsOwnerAndContextIsRestored() throws Exception {
		final TestSession session = new TestSession();
		final BatchTransportExecutor<String> pool = builder().build().registerSession("cluster", session.session);
		try {
			onBoundedCaller(() -> {
				final BatchTransportOperation<String, Exception> operation = (selected, transport) -> {
					assertSelfCloseRejected(pool);
					assertThat(pool.isShutdown()).isFalse();
					return "still open";
				};
				assertThat(pool.execute("cluster", session.session, operation))
						.isEqualTo("still open");
				final String nextResult = pool.execute("cluster", (selected, transport) -> "usable");
				assertThat(nextResult).isEqualTo("usable");
				pool.close();
				return null;
			});
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@ParameterizedTest
	@EnumSource(ExecutionMode.class)
	void submittedCallbackCannotCloseItsOwner(final ExecutionMode mode) throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService borrowed = mode == ExecutionMode.OWNED ? null
				: mode == ExecutionMode.SUPPLIED ? Executors.newSingleThreadExecutor() : directExecutor();
		final BatchTransportExecutor<String> pool = (borrowed == null ? builder() : builder().withExecutorService(borrowed))
				.build().registerSession("cluster", session.session);
		try {
			onBoundedCaller(() -> {
				assertThat(pool.submit("cluster", (selected, transport) -> {
					assertSelfCloseRejected(pool);
					assertThat(pool.isShutdown()).isFalse();
					return "still open";
				}).get(2, SECONDS)).isEqualTo("still open");
				pool.close();
				return null;
			});
		} finally {
			if (borrowed != null && mode == ExecutionMode.SUPPLIED) {
				borrowed.shutdownNow();
				assertThat(borrowed.awaitTermination(5, SECONDS)).isTrue();
			}
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void inlineCompletionCannotCloseItsOwner(final boolean callbackFails) throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService workers = Executors.newSingleThreadExecutor();
		final BatchTransportExecutor<String> pool = builder().withExecutorService(workers).build().registerSession("cluster", session.session);
		final CountDownLatch started = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		final IOException callbackFailure = new IOException("callback failed");
		try {
			final CompletableFuture<String> operation = pool.submit("cluster", (selected, transport) -> {
				started.countDown();
				assertThat(release.await(5, SECONDS)).isTrue();
				if (callbackFails) {
					throw callbackFailure;
				}
				return "result";
			});
			assertThat(started.await(5, SECONDS)).isTrue();
			final CompletableFuture<Void> completion = operation.handle((result, failure) -> {
				assertThat(failure).isSameAs(callbackFails ? callbackFailure : null);
				assertSelfCloseRejected(pool);
				assertThat(pool.isShutdown()).isFalse();
				return null;
			});
			release.countDown();
			completion.get(2, SECONDS);
			// The same borrowed worker is free of this facade's context after completion (including failure).
			workers.submit(pool::close).get(2, SECONDS);
			assertThat(workers.isShutdown()).isFalse();
		} finally {
			release.countDown();
			workers.shutdownNow();
			assertThat(workers.awaitTermination(5, SECONDS)).isTrue();
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void inlineForcedCancellationCannotCloseBeforeCleanupCanStart() throws Exception {
		final ExecutorService queuedExecutor = mock(ExecutorService.class);
		final BatchTransportExecutor<String> pool = builder().withExecutorService(queuedExecutor).build();
		final CompletableFuture<Void> queued = pool.submit("cluster", (selected, transport) -> null);
		final CompletableFuture<Void> completion = queued.handle((result, failure) -> {
			assertThat(failure).isInstanceOf(BatchTransportException.class);
			assertThat(((BatchTransportException) failure).getKind()).isEqualTo(MailFailureKind.CANCELLED);
			assertSelfCloseRejected(pool);
			return null;
		});
		try {
			onBoundedCaller(() -> {
				pool.shutdownNow().get(2, SECONDS);
				completion.get(2, SECONDS);
				pool.close();
				return null;
			});
			verify(queuedExecutor, never()).shutdown();
			verify(queuedExecutor, never()).shutdownNow();
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void nestedFacadesRetainEveryOwnerAndRestoreOuterContextAfterFailure() throws Exception {
		final TestSession outerSession = new TestSession();
		final TestSession innerSession = new TestSession();
		final BatchTransportExecutor<String> outer = builder().withMaxPoolSize(2).build().registerSession("cluster", outerSession.session);
		final BatchTransportExecutor<String> inner = builder().build().registerSession("cluster", innerSession.session);
		final IOException callbackFailure = new IOException("nested callback failed");
		try {
			onBoundedCaller(() -> {
				outer.execute("cluster", (selected, transport) -> {
					assertThat(catchThrowable(() -> inner.execute("cluster", (innerSelected, innerTransport) -> {
						assertSelfCloseRejected(outer);
						assertSelfCloseRejected(inner);
						throw callbackFailure;
					}))).isSameAs(callbackFailure);
					assertSelfCloseRejected(outer);
					assertThat(outer.isShutdown()).isFalse();
					assertThat(inner.isShutdown()).isFalse();
					// Closing a different facade is safe once its nested operation has unwound.
					inner.close();
					return null;
				});
				outer.close();
				return null;
			});
		} finally {
			inner.shutdownNow().get(5, SECONDS);
			outer.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void nestedOperationsOfSameFacadeRetainOuterOwnerAfterInnerFailure() throws Exception {
		final TestSession session = new TestSession();
		final BatchTransportExecutor<String> pool = builder().withMaxPoolSize(2).build().registerSession("cluster", session.session);
		final IOException callbackFailure = new IOException("inner callback failed");
		try {
			onBoundedCaller(() -> {
				pool.execute("cluster", (selected, transport) -> {
					assertThat(catchThrowable(() -> pool.execute("cluster", (nestedSession, nestedTransport) -> {
						assertSelfCloseRejected(pool);
						throw callbackFailure;
					}))).isSameAs(callbackFailure);
					assertSelfCloseRejected(pool);
					assertThat(pool.isShutdown()).isFalse();
					return null;
				});
				pool.close();
				return null;
			});
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void callbacksMayInitiateNonblockingShutdown(final boolean force) throws Exception {
		final TestSession session = new TestSession();
		final BatchTransportExecutor<String> pool = builder().build().registerSession("cluster", session.session);
		try {
			final CompletableFuture<Void> cleanup = onBoundedCaller(() -> pool.execute("cluster", (selected, transport) -> {
				final CompletableFuture<Void> initiated = force ? pool.shutdownNow() : pool.shutdown();
				assertThat(initiated).isNotDone();
				return initiated;
			}));
			cleanup.get(5, SECONDS);
			pool.close();
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void directExecutorRestoresContextBeforeAlreadyCompletedFutureContinuation() throws Exception {
		final TestSession session = new TestSession();
		final ExecutorService direct = directExecutor();
		final BatchTransportExecutor<String> pool = builder().withExecutorService(direct).build().registerSession("cluster", session.session);
		try {
			onBoundedCaller(() -> {
				pool.submit("cluster", (selected, transport) -> "done").thenRun(pool::close).get(2, SECONDS);
				return null;
			});
			verify(direct, never()).shutdown();
			verify(direct, never()).shutdownNow();
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	@Test
	void interruptedCloseLeavesTheGracefulShutdownForAnotherCaller() throws Exception {
		final var pool = builder().withExecutorService(mock(ExecutorService.class)).build();
		final var pending = pool.submit("cluster", (selected, transport) -> null);
		final var graceful = pool.shutdown();
		try {
			Thread.currentThread().interrupt();
			final Throwable failure = catchThrowable(pool::close);
			assertThat(Thread.interrupted()).isTrue();
			assertThat(failure).isInstanceOf(BatchTransportException.class).hasCauseInstanceOf(InterruptedException.class);
			assertThat(pending).isNotDone();
			assertThat(graceful).isNotDone();
		} finally {
			Thread.interrupted();
			pool.shutdownNow().get(5, SECONDS);
		}
		graceful.get(5, SECONDS);
	}

	@Test
	void forcedShutdownDuringConnectionSetupRejectsTheLateLease() throws Exception {
		final TestSession session = new TestSession();
		final AtomicBoolean entered = new AtomicBoolean();
		try (var pool = builder().build().registerSession("cluster", session.session)) {
			doAnswer(call -> {
				pool.shutdownNow();
				return null;
			}).when(session.transport).connect();

			assertThatThrownBy(() -> pool.execute("cluster", (selected, transport) -> {
				entered.set(true);
				return null;
			})).isInstanceOf(BatchTransportException.class).hasMessageContaining("shutting down");
			assertThat(entered).isFalse();
		}
		verify(session.transport).close();
	}

	@Test
	void rejectedSchedulingRestoresContextAndPreservesOriginalCause() throws Exception {
		final ExecutorService rejecting = mock(ExecutorService.class);
		final RejectedExecutionException rejection = new RejectedExecutionException("deliberate rejection");
		doThrow(rejection).when(rejecting).execute(any(Runnable.class));
		final BatchTransportExecutor<String> pool = builder().withExecutorService(rejecting).build();
		try {
			onBoundedCaller(() -> {
				final Throwable failure = catchThrowable(() -> pool.submit("cluster", (selected, transport) -> null).get(2, SECONDS));
				assertThat(failure).hasCauseInstanceOf(BatchTransportException.class).hasRootCause(rejection);
				assertThat(((BatchTransportException) failure.getCause()).getKind()).isEqualTo(MailFailureKind.CAPACITY);
				assertThat(pool.isShutdown()).isFalse();
				pool.close();
				return null;
			});
		} finally {
			pool.shutdownNow().get(5, SECONDS);
		}
	}

	private static void mutate(final CompletableFuture<Void> view, final ViewMutation mutation) throws Exception {
		switch (mutation) {
			case COMPLETE:
				assertThat(view.complete(null)).isTrue();
				break;
			case FAIL:
				assertThat(view.completeExceptionally(new IllegalStateException("caller failure"))).isTrue();
				break;
			case CANCEL:
				assertThat(view.cancel(true)).isTrue();
				break;
			case TIME_OUT:
				assertThat(catchThrowable(() -> view.orTimeout(1, MILLISECONDS).get(2, SECONDS))).hasCauseInstanceOf(TimeoutException.class);
				break;
			case COMPLETE_ON_TIMEOUT:
				view.completeOnTimeout(null, 1, MILLISECONDS).get(2, SECONDS);
				break;
			case OBTRUDE_VALUE:
				view.obtrudeValue(null);
				break;
			case OBTRUDE_FAILURE:
				view.obtrudeException(new IllegalStateException("caller failure"));
				break;
			default:
				throw new AssertionError(mutation);
		}
	}

	private static void assertSelfCloseRejected(final BatchTransportExecutor<?> pool) {
		assertThat(catchThrowable(pool::close)).isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("own shutdown").hasMessageContaining("application thread");
	}

	private static <T> T onBoundedCaller(final Callable<T> operation) throws Exception {
		final FutureTask<T> result = new FutureTask<>(operation);
		final Thread caller = new Thread(result, "batch shutdown regression caller");
		caller.start();
		try {
			return result.get(3, SECONDS);
		} finally {
			// Release the old, unguarded self-wait as well, so a failing regression cannot leave a stuck caller behind.
			caller.interrupt();
			caller.join(SECONDS.toMillis(5));
			assertThat(caller.isAlive()).isFalse();
		}
	}

	private static ExecutorService directExecutor() {
		final ExecutorService direct = mock(ExecutorService.class);
		doAnswer(invocation -> {
			invocation.<Runnable>getArgument(0).run();
			return null;
		}).when(direct).execute(any(Runnable.class));
		return direct;
	}

	private static BatchTransportExecutorBuilder<String> builder() {
		return BatchTransportExecutor.<String>builder().withCorePoolSize(0).withMaxPoolSize(1)
				.withClaimTimeout(Duration.ofSeconds(1)).withExpireAfter(Duration.ofMinutes(1)).withThreadPoolSize(1);
	}

	private static final class TestSession {
		private final Session session = mock(Session.class);
		private final Transport probe = mock(Transport.class);
		private final Transport transport = mock(Transport.class);

		private TestSession() throws Exception {
			when(session.getProperties()).thenReturn(new Properties());
			when(probe.getURLName()).thenReturn(new URLName("smtp", "localhost", 25, null, null, null));
			when(transport.getURLName()).thenReturn(new URLName("smtp", "localhost", 25, null, null, null));
			when(transport.isConnected()).thenReturn(true);
			when(session.getTransport()).thenReturn(probe, transport);
		}
	}
}
