package org.simplejavamail.batch;

import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.internal.batchsupport.BatchTransportEngine;
import org.simplejavamail.internal.batchsupport.concurrent.NonJvmBlockingThreadPoolExecutor;
import org.simplejavamail.internal.configresolution.ConfigurationChoice;
import org.simplejavamail.internal.configresolution.ConfigurationDeclaration;
import org.simplejavamail.internal.configresolution.ConfigurationOrigin;
import org.simplejavamail.internal.configresolution.ConfigurationResolver;
import org.simplejavamail.internal.configresolution.ConfigurationSetting;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Reuse SMTP connections when your application already works with Jakarta Mail.
 * Register your {@link Session} and let each callback use a connected transport.
 * The pool can reuse the connection when the callback returns normally. If an exception
 * or error escapes, the pool discards that connection.
 * <p>
 * Use try-with-resources to finish accepted operations before closing the pools.
 * If you supplied an {@link BatchTransportExecutorBuilder#withExecutorService(ExecutorService) executor},
 * keep it running until then and shut it down yourself.
 *
 * @param <K> type of the key that groups Sessions into a cluster
 * @see #close()
 * @see #shutdown()
 * @see #shutdownNow()
 */
public final class BatchTransportExecutor<K> implements AutoCloseable {

	/** Session property containing a fixed OAuth2 access token. */
	public static final String OAUTH2_TOKEN_PROPERTY = "simplejavamail.oauth2.token";
	/** Session property containing a {@code Supplier<String>} that resolves an OAuth2 access token on connect/reconnect. */
	public static final String OAUTH2_TOKEN_PROVIDER_PROPERTY = "simplejavamail.oauth2.token.provider";

	private enum State { OPEN, CLOSING, CLOSED }

	private static final ThreadLocal<ExecutionContext> CURRENT_EXECUTION = new ThreadLocal<>();
	private static final List<ConfigurationOrigin.Kind> CLUSTER_BEFORE_DEFAULT = List.of(
			ConfigurationOrigin.Kind.OVERRIDE, ConfigurationOrigin.Kind.DERIVED);

	private final Object lifecycleMonitor = new Object();
	private final BatchTransportEngine<K> engine;
	private final ThreadLocal<Boolean> comparingConfiguration = new ThreadLocal<>();
	private final BatchTransportPoolConfiguration defaultPoolConfiguration;
	private final Map<K, BatchTransportPoolConfiguration> clusterConfigurations;
	private final ExecutorService executorService;
	private final boolean ownsExecutorService;
	private final Consumer<Runnable> launchCleanup;
	private final Set<AsyncSubmission<?>> asyncSubmissions = new HashSet<>();
	private volatile State state = State.OPEN;
	private int acceptedOperations;
	private boolean canEscalate = true;
	@Nullable private CompletableFuture<Void> shutdownCompletion;

	BatchTransportExecutor(final BatchTransportPoolConfiguration defaultPoolConfiguration,
			final Map<K, BatchTransportPoolConfiguration> clusterConfigurations,
			final ExecutorService suppliedExecutorService, final int threadPoolSize,
			final int threadPoolKeepAliveMillis) {
		this(defaultPoolConfiguration, clusterConfigurations, suppliedExecutorService, threadPoolSize,
				threadPoolKeepAliveMillis, cleanupLauncher());
	}

	BatchTransportExecutor(final BatchTransportPoolConfiguration defaultPoolConfiguration,
			final Map<K, BatchTransportPoolConfiguration> clusterConfigurations,
			final ExecutorService suppliedExecutorService, final int threadPoolSize,
			final int threadPoolKeepAliveMillis, final Consumer<Runnable> launchCleanup) {
		this.defaultPoolConfiguration = defaultPoolConfiguration;
		this.clusterConfigurations = clusterConfigurations;
		this.engine = new BatchTransportEngine<>(defaultPoolConfiguration);
		this.ownsExecutorService = suppliedExecutorService == null;
		this.executorService = ownsExecutorService
				? new NonJvmBlockingThreadPoolExecutor(threadPoolSize, threadPoolKeepAliveMillis)
				: suppliedExecutorService;
		this.launchCleanup = launchCleanup;
	}

	private static Consumer<Runnable> cleanupLauncher() {
		final ClassLoader providerLoader = Thread.currentThread().getContextClassLoader();
		return cleanup -> {
			// A borrowed Session's provider still needs its class loader. Inheritable
			// application state could run code before the shutdown worker even starts.
			final Thread worker = new Thread(null, cleanup, "Simple Java Mail batch transport shutdown", 0, false);
			worker.setContextClassLoader(providerLoader);
			worker.setDaemon(false);
			worker.start();
		};
	}

	/**
	 * Choose how to pool connections for your Sessions.
	 *
	 * @param <K> type of the key that groups Sessions into a cluster
	 * @return a new builder
	 */
	public static <K> BatchTransportExecutorBuilder<K> builder() {
		return new BatchTransportExecutorBuilder<>();
	}

	/**
	 * Add a Session to a cluster. Registering the same Session under the same key again is safe.
	 * You keep the Session, its properties and any token supplier. Keep their configuration stable
	 * while registered. Choose a transport other than {@code smtppool} because this executor
	 * already pools the connections.
	 * <p>
	 * Each Session supplies its own credentials when a connection opens or reconnects.
	 * The executor remembers the token source at registration without adding properties to your
	 * Session. A token supplier takes precedence over a fixed token. Within each kind, the
	 * Simple Java Mail property takes precedence over the legacy pool property. Without either
	 * source, the Session's normal authentication applies.
	 *
	 * @param clusterKey cluster to register with
	 * @param session your Jakarta Mail Session
	 * @return this executor
	 * @throws BatchTransportException if the Session selects {@code smtppool} or shutdown starts
	 *         before the executor admits the inspected Session for registration
	 */
	public BatchTransportExecutor<K> registerSession(final K clusterKey, final Session session) {
		Objects.requireNonNull(clusterKey, "clusterKey");
		Objects.requireNonNull(session, "session");
		requireIndependentClusterAccess();
		synchronized (lifecycleMonitor) {
			ensureOpen("register a Session");
		}
		// Looking up and closing the disconnected provider can call application code.
		// Only the checked registration is published, and shutdown may win in between.
		final var registration = engine.prepareRegistration(clusterKey, session, configurationFor(clusterKey));
		engine.registerPrepared(registration, () -> ensureOpen("register a Session"));
		return this;
	}

	private void requireIndependentClusterAccess() {
		if (!clusterConfigurations.isEmpty() && comparingConfiguration.get() != null) {
			throw new IllegalStateException("A cluster key cannot change membership or claim a connection while this executor is comparing it.");
		}
		engine.requireIndependentChange();
	}

	private BatchTransportPoolConfiguration configurationFor(final K clusterKey) {
		if (clusterConfigurations.isEmpty()) { return resolveClusterConfiguration(clusterKey); }
		comparingConfiguration.set(Boolean.TRUE);
		try { return resolveClusterConfiguration(clusterKey); }
		finally { comparingConfiguration.remove(); }
	}

	/** Standalone cluster choices replace the complete pool value, including an absent creation-age threshold. */
	private BatchTransportPoolConfiguration resolveClusterConfiguration(final K clusterKey) {
		final ConfigurationSetting<BatchTransportPoolConfiguration> setting = ConfigurationSetting.of("batch.pool", "configuration");
		final BatchTransportPoolConfiguration supplied = clusterConfigurations.get(clusterKey);
		final ConfigurationChoice<BatchTransportPoolConfiguration> clusterChoice = !clusterConfigurations.containsKey(clusterKey)
				? ConfigurationChoice.inherit() : supplied == null ? ConfigurationChoice.remove() : ConfigurationChoice.set(supplied);
		return ConfigurationResolver.resolve(setting, List.of(
				ConfigurationDeclaration.of(setting, clusterChoice,
						ConfigurationOrigin.of(ConfigurationOrigin.Kind.OVERRIDE, "poolConfiguration", "withClusterConfiguration")),
				ConfigurationDeclaration.of(setting, ConfigurationChoice.set(defaultPoolConfiguration),
						ConfigurationOrigin.of(ConfigurationOrigin.Kind.DERIVED, "poolConfiguration", "default pool configuration"))),
				CLUSTER_BEFORE_DEFAULT).valueOrNull();
	}

	/**
	 * Runs an operation using whichever registered Session the cluster selects.
	 *
	 * @param clusterKey target cluster
	 * @param operation callback-scoped work
	 * @param <T> result type
	 * @param <E> checked callback failure type
	 * @return the callback result
	 * @throws E when the callback fails
	 * @throws BatchTransportException when acquisition or lifecycle management fails
	 */
	public <T, E extends Exception> T execute(final K clusterKey,
			final BatchTransportOperation<T, E> operation) throws E {
		return executeAccepted(clusterKey, null, operation);
	}

	/**
	 * Runs an operation using one exact Session registered under the cluster key.
	 *
	 * @param clusterKey target cluster
	 * @param session exact registered Session to use
	 * @param operation callback-scoped work
	 * @param <T> result type
	 * @param <E> checked callback failure type
	 * @return the callback result
	 * @throws E when the callback fails
	 * @throws BatchTransportException when the Session is not registered or acquisition fails
	 */
	public <T, E extends Exception> T execute(final K clusterKey, final Session session,
			final BatchTransportOperation<T, E> operation) throws E {
		return executeAccepted(clusterKey, Objects.requireNonNull(session, "session"), operation);
	}

	/**
	 * Submits an operation using whichever registered Session the cluster selects.
	 *
	 * @param clusterKey target cluster
	 * @param operation callback-scoped work
	 * @param <T> result type
	 * @param <E> checked callback failure type
	 * @return a future completed with the callback result or original callback failure
	 */
	public <T, E extends Exception> CompletableFuture<T> submit(final K clusterKey,
			final BatchTransportOperation<T, E> operation) {
		return submitAccepted(clusterKey, null, operation);
	}

	/**
	 * Submits an operation using one exact Session registered under the cluster key.
	 *
	 * @param clusterKey target cluster
	 * @param session exact registered Session to use
	 * @param operation callback-scoped work
	 * @param <T> result type
	 * @param <E> checked callback failure type
	 * @return a future completed with the callback result or original callback failure
	 */
	public <T, E extends Exception> CompletableFuture<T> submit(final K clusterKey, final Session session,
			final BatchTransportOperation<T, E> operation) {
		return submitAccepted(clusterKey, Objects.requireNonNull(session, "session"), operation);
	}

	/**
	 * Start closing the pools and get a future you can wait for later. For example, a callback
	 * can request shutdown and return so the last operation can finish.
	 * <p>
	 * New work and registrations stop immediately. Accepted operations finish before the pools
	 * and built-in executor close. Keep any executor you supplied running until then.
	 * <p>
	 * The future waits for all connection close attempts to finish and reports pool shutdown
	 * failures. Shutdown can still succeed if an individual connection failed to close.
	 * <p>
	 * Repeated calls follow the same cleanup. Completing, cancelling or timing out one future
	 * affects only your copy. If the cleanup thread could not start, call this method again
	 * to retry cleanup. The executor stays closed to new work.
	 *
	 * @return a fresh future that completes when cleanup finishes or reports the cleanup failure
	 * @see #close()
	 * @see #shutdownNow()
	 */
	public CompletableFuture<Void> shutdown() {
		return detachedView(beginShutdown(false));
	}

	/**
	 * Cancel queued operations and discard active connections, even if you already called
	 * {@link #shutdown()}. This interrupts the built-in workers and leaves your own executor
	 * running. A callback that ignores interruption can still delay shutdown.
	 * <p>
	 * If you call this from a callback, return before waiting elsewhere. As with {@link #shutdown()},
	 * you can call again if the cleanup thread failed to start.
	 *
	 * @return a fresh future reporting the same cleanup result as {@link #shutdown()}
	 */
	public CompletableFuture<Void> shutdownNow() {
		return detachedView(beginShutdown(true));
	}

	/**
	 * Reports whether shutdown has begun.
	 *
	 * @return {@code true} once this facade no longer accepts new work
	 */
	public boolean isShutdown() {
		synchronized (lifecycleMonitor) {
			return state != State.OPEN;
		}
	}

	/**
	 * Finish accepted operations and close the pools before returning. Use try-with-resources
	 * around a job that sends several reports.
	 * <p>
	 * From an operation, a completion callback or code that starts a worker, call {@link #shutdown()}
	 * and return. Waiting there can prevent the job from finishing. Follow the same rule in a pool
	 * callback, such as a token supplier, even when closing a different executor.
	 * <p>
	 * Changing a future returned by {@link #shutdown()} or {@link #shutdownNow()} cannot change what
	 * this method waits for. As with {@link #shutdown()}, a normal return does not guarantee
	 * that every returned connection closed successfully.
	 *
	 * @throws IllegalStateException if the call would wait for its own work or a pool callback tries
	 *         to wait for unfinished shutdown
	 * @throws BatchTransportException if cleanup fails or the caller is interrupted while waiting.
	 *         An interruption leaves the thread's interrupt flag set.
	 * @see <a href="https://www.simplejavamail.org/smtp-connection-pooling.html#option-batch-facade">Using a standalone pool</a>
	 */
	@Override
	public void close() {
		if (PoolCallbackScope.isActive()) {
			// A refused launch also settles a future, but another caller can still retry cleanup.
			// Only CLOSED publishes a final, irreplaceable future to a reader outside the monitor.
			final CompletableFuture<Void> completion = state == State.CLOSED ? shutdownCompletion : null;
			if (completion == null || !completion.isDone()) {
				throw new IllegalStateException("A connection pool callback cannot wait for batch executor shutdown. "
						+ "Call shutdown() and return from the callback. Wait for cleanup on an independent thread.");
			}
			awaitShutdown(completion);
			return;
		}
		for (ExecutionContext context = CURRENT_EXECUTION.get(); context != null; context = context.previous) {
			if (context.owner == this && context.retainsOperation()) {
				throw new IllegalStateException("This caller cannot wait for its own shutdown. Call shutdown() and return, then wait on an independent application thread.");
			}
		}
		awaitShutdown(beginShutdown(false));
	}

	private void awaitShutdown(final CompletableFuture<Void> completion) {
		try {
			completion.get();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CLEANUP, "Interrupted while shutting down batch transport resources", interrupted);
		} catch (ExecutionException failure) {
			final Throwable cause = failure.getCause();
			if (cause instanceof BatchTransportException) {
				throw (BatchTransportException) cause;
			}
			throw new BatchTransportException(MailFailureKind.CLEANUP, "Unable to shut down batch transport resources", cause);
		}
	}

	private <T, E extends Exception> T executeAccepted(final K clusterKey, final Session stickySession,
			final BatchTransportOperation<T, E> operation) throws E {
		Objects.requireNonNull(clusterKey, "clusterKey");
		Objects.requireNonNull(operation, "operation");
		requireIndependentClusterAccess();
		beginOperation();
		final ExecutionContext previous = enterExecution();
		try {
			return engine.execute(clusterKey, stickySession, operation);
		} finally {
			finishOperation();
			restoreExecution(previous);
		}
	}

	private ExecutionContext enterExecution() {
		return enterExecution(null);
	}

	private ExecutionContext enterExecution(@Nullable final AtomicBoolean handoffFinished) {
		final ExecutionContext previous = CURRENT_EXECUTION.get();
		CURRENT_EXECUTION.set(new ExecutionContext(this, previous, handoffFinished));
		return previous;
	}

	private static void restoreExecution(final ExecutionContext previous) {
		if (previous == null) {
			CURRENT_EXECUTION.remove();
		} else {
			CURRENT_EXECUTION.set(previous);
		}
	}

	private static final class ExecutionContext {
		private final BatchTransportExecutor<?> owner;
		private final ExecutionContext previous;
		@Nullable private final AtomicBoolean handoffFinished;

		private ExecutionContext(final BatchTransportExecutor<?> owner, final ExecutionContext previous,
				@Nullable final AtomicBoolean handoffFinished) {
			this.owner = owner;
			this.previous = previous;
			this.handoffFinished = handoffFinished;
		}

		boolean retainsOperation() {
			return handoffFinished == null || !handoffFinished.get();
		}
	}

	private <T, E extends Exception> CompletableFuture<T> submitAccepted(final K clusterKey, final Session stickySession,
			final BatchTransportOperation<T, E> operation) {
		Objects.requireNonNull(clusterKey, "clusterKey");
		Objects.requireNonNull(operation, "operation");
		final AsyncSubmission<T> submission = new AsyncSubmission<>(clusterKey, stickySession, operation);
		synchronized (lifecycleMonitor) {
			ensureOpen("submit work");
			acceptedOperations++;
			asyncSubmissions.add(submission);
		}
		final ExecutionContext previous = enterExecution(submission.operationFinished);
		try {
			executorService.execute(submission);
		} catch (RuntimeException schedulingFailure) {
			submission.rejectUnstarted(new BatchTransportException(MailFailureKind.CAPACITY,
					"Unable to schedule batch transport work", schedulingFailure));
		} catch (Error schedulingFailure) {
			submission.rejectUnstarted(schedulingFailure);
			throw schedulingFailure;
		} finally {
			restoreExecution(previous);
		}
		return submission.future;
	}

	private void beginOperation() {
		synchronized (lifecycleMonitor) {
			ensureOpen("execute work");
			acceptedOperations++;
		}
	}

	private void finishOperation() {
		synchronized (lifecycleMonitor) {
			acceptedOperations--;
			lifecycleMonitor.notifyAll();
		}
	}

	private CompletableFuture<Void> beginShutdown(final boolean force) {
		final boolean startWorker;
		final CompletableFuture<Void> completion;
		final ArrayList<AsyncSubmission<?>> submissionsToCancel;
		synchronized (lifecycleMonitor) {
			startWorker = shutdownCompletion == null;
			if (startWorker) {
				state = State.CLOSING;
				shutdownCompletion = new CompletableFuture<>();
			}
			completion = shutdownCompletion;
			if (force && canEscalate && state != State.CLOSED) {
				submissionsToCancel = new ArrayList<>(asyncSubmissions);
				canEscalate = false;
				// Cleanup cannot retire pools while the force path still owes cancellation.
				acceptedOperations++;
			} else {
				submissionsToCancel = null;
			}
		}

		try {
			if (submissionsToCancel != null) {
				cancelAcceptedWork(submissionsToCancel);
			}
		} finally {
			if (startWorker) {
				startCleanup(completion);
			}
		}
		return completion;
	}

	private void cancelAcceptedWork(final List<AsyncSubmission<?>> submissions) {
		final ExecutionContext previous = enterExecution();
		try {
			try {
				engine.stopClaimsAndInvalidateActiveLeases();
			} finally {
				cancelSubmissions(submissions);
			}
		} finally {
			finishOperation();
			restoreExecution(previous);
		}
	}

	private void cancelSubmissions(final List<AsyncSubmission<?>> submissions) {
		final BatchTransportException cancellation = new BatchTransportException(MailFailureKind.CANCELLED,
				"Batch transport work was cancelled by forced shutdown", null);
		for (AsyncSubmission<?> submission : submissions) {
			submission.cancel(cancellation);
		}
		if (ownsExecutorService) {
			executorService.shutdownNow();
		}
	}

	private void startCleanup(final CompletableFuture<Void> completion) {
		try {
			launchCleanupWorker();
		} catch (RuntimeException | Error startupFailure) {
			// Entry stays closed. Existing views settle, and a later call can take
			// responsibility for launching cleanup. A callback must never drain inline.
			synchronized (lifecycleMonitor) {
				shutdownCompletion = null;
			}
			completion.completeExceptionally(new BatchTransportException(MailFailureKind.CLEANUP,
					"Unable to start batch transport cleanup. Call shutdown again to retry cleanup.", startupFailure));
		}
	}

	private void launchCleanupWorker() {
		// Thread construction can call the launching thread's getContextClassLoader(). It cannot
		// wait for the worker it has yet to start. Leave this scope before completing a failed launch.
		final ExecutionContext previous = enterExecution();
		try {
			launchCleanup.accept(this::completeShutdown);
		} finally {
			restoreExecution(previous);
		}
	}

	private static CompletableFuture<Void> detachedView(final CompletableFuture<Void> completion) {
		final CompletableFuture<Void> view = new CompletableFuture<>();
		completion.whenComplete((result, failure) -> {
			if (failure == null) {
				view.complete(null);
			} else {
				view.completeExceptionally(failure);
			}
		});
		return view;
	}

	private void completeShutdown() {
		try {
			awaitAcceptedWork();
			closeOwnedResources();
			completeShutdownFuture(null);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			completeShutdownFuture(new BatchTransportException(MailFailureKind.CLEANUP, "Batch transport shutdown was interrupted", interrupted));
		} catch (ExecutionException failure) {
			completeShutdownFuture(new BatchTransportException(MailFailureKind.CLEANUP, "Unable to close all SMTP connection pools", failure.getCause()));
		} catch (RuntimeException | Error failure) {
			completeShutdownFuture(failure instanceof BatchTransportException
					? failure
					: new BatchTransportException(MailFailureKind.CLEANUP, "Unable to close batch transport resources", failure));
		}
	}

	private void awaitAcceptedWork() throws InterruptedException {
		synchronized (lifecycleMonitor) {
			while (acceptedOperations != 0) {
				lifecycleMonitor.wait();
			}
			// Every callback, inline continuation and earlier cancellation has returned.
			// Later shutdownNow calls can only join cleanup once we stop counting work.
			canEscalate = false;
		}
	}

	private void closeOwnedResources() throws InterruptedException, ExecutionException {
		try {
			stopOwnedExecutor();
		} catch (InterruptedException | RuntimeException | Error failure) {
			// Pool cleanup is still owed if terminating the executor fails.
			try {
				engine.shutdown().get();
			} catch (InterruptedException | ExecutionException | RuntimeException | Error cleanupFailure) {
				if (cleanupFailure != failure) {
					failure.addSuppressed(cleanupFailure);
				}
			}
			throw failure;
		}
		engine.shutdown().get();
	}

	private void stopOwnedExecutor() throws InterruptedException {
		if (!ownsExecutorService) {
			return;
		}
		executorService.shutdown();
		while (!executorService.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) {
			// Continue waiting until the module-owned workers have terminated.
		}
	}

	private void completeShutdownFuture(final Throwable failure) {
		final CompletableFuture<Void> future;
		synchronized (lifecycleMonitor) {
			state = State.CLOSED;
			future = shutdownCompletion;
			lifecycleMonitor.notifyAll();
		}
		if (failure == null) {
			future.complete(null);
		} else {
			future.completeExceptionally(failure);
		}
	}

	private void ensureOpen(final String operation) {
		if (state != State.OPEN) {
			throw new BatchTransportException("Cannot " + operation + " after shutdown has begun");
		}
	}

	private final class AsyncSubmission<T> implements Runnable {
		private final K clusterKey;
		private final Session stickySession;
		private final BatchTransportOperation<T, ? extends Exception> operation;
		private final CompletableFuture<T> future = new CompletableFuture<>();
		private final AtomicBoolean executionClaimed = new AtomicBoolean();
		private final AtomicBoolean operationFinished = new AtomicBoolean();

		private AsyncSubmission(final K clusterKey, final Session stickySession,
				final BatchTransportOperation<T, ? extends Exception> operation) {
			this.clusterKey = clusterKey;
			this.stickySession = stickySession;
			this.operation = operation;
		}

		@Override
		public void run() {
			if (!executionClaimed.compareAndSet(false, true)) {
				return;
			}
			final ExecutionContext previous = enterExecution();
			try {
				// A borrowed executor may run this task inline from a cluster key comparison.
				requireIndependentClusterAccess();
				future.complete(engine.execute(clusterKey, stickySession, operation));
			} catch (Throwable failure) {
				future.completeExceptionally(failure);
			} finally {
				finish();
				restoreExecution(previous);
			}
		}

		private void cancel(final Throwable failure) {
			// Forced shutdown may report cancellation before a running callback returns.
			completeExceptionally(failure, executionClaimed.compareAndSet(false, true));
		}

		private void rejectUnstarted(final Throwable failure) {
			// The executor can throw after another thread has already taken the task.
			if (executionClaimed.compareAndSet(false, true)) {
				completeExceptionally(failure, true);
			}
		}

		private void completeExceptionally(final Throwable failure, final boolean canRetire) {
			// Cancellation may invoke user continuations inline, before this submission releases its accepted operation.
			final ExecutionContext previous = enterExecution();
			try {
				future.completeExceptionally(failure);
			} finally {
				if (canRetire) {
					finish();
				}
				restoreExecution(previous);
			}
		}

		private void finish() {
			if (operationFinished.compareAndSet(false, true)) {
				synchronized (lifecycleMonitor) {
					asyncSubmissions.remove(this);
					acceptedOperations--;
					lifecycleMonitor.notifyAll();
				}
			}
		}
	}
}
