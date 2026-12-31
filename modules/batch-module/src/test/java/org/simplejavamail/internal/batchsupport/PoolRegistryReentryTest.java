package org.simplejavamail.internal.batchsupport;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.batch.BatchTransportExecutor;
import org.simplejavamail.batch.BatchTransportPoolConfiguration;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@Timeout(20)
class PoolRegistryReentryTest {
	private static final BatchTransportPoolConfiguration SETTINGS = BatchTransportPoolConfiguration.builder()
			.withMaxPoolSize(1).withExpireAfter(Duration.ZERO).withClaimTimeout(Duration.ofSeconds(1)).build();

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void comparingAKeyCannotPublishAnotherMemberInTheSameRegistry(final boolean configured) throws Exception {
		final Key key = new Key();
		final Session owner = session();
		final Session nested = session();
		final var builder = BatchTransportExecutor.<Key>builder().withDefaultPoolConfiguration(SETTINGS);
		if (configured) { builder.withClusterConfiguration(new Key(), SETTINGS); }
		try (var pool = builder.build(); var independent = builder.build()) {
			final AtomicReference<Throwable> refused = new AtomicReference<>();
			key.onComparison = () -> {
				independent.registerSession(key, nested);
				refused.set(catchThrowable(() -> pool.registerSession(key, nested)));
			};
			pool.registerSession(key, owner);
			assertThat(refused.get()).isInstanceOf(IllegalStateException.class);
			assertThatThrownBy(() -> pool.execute(key, nested, (session, transport) -> session)).isInstanceOf(BatchTransportException.class);
			assertThat(borrow(pool, key)).isSameAs(owner);
			assertThat(borrow(pool, key)).isSameAs(owner);
			assertThat(borrow(independent, key)).isSameAs(nested);
			pool.registerSession(key, nested);
			final Session selected = pool.execute(key, nested, (session, transport) -> session);
			assertThat(selected).isSameAs(nested);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void onlyAnInlineBorrowRunsInsideTheConfigurationComparison(final boolean inline) throws Exception {
		final Key key = new Key();
		final Session owner = session();
		final ExecutorService workers = inline ? mock(ExecutorService.class) : Executors.newSingleThreadExecutor();
		if (inline) {
			doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(workers).execute(any(Runnable.class));
		}
		try (var independent = BatchTransportExecutor.<Key>builder().build();
			 var pool = BatchTransportExecutor.<Key>builder().withExecutorService(workers)
					 .withClusterConfiguration(key, SETTINGS).build().registerSession(key, owner)) {
			final AtomicReference<CompletableFuture<Session>> attempted = new AtomicReference<>();
			key.onComparison = () -> {
				// Immutable configuration lookup precedes publication and holds no registry lock.
				independent.close();
				attempted.set(pool.submit(key, (selected, transport) -> selected));
			};
			pool.registerSession(key, owner);
			assertThat(independent.isShutdown()).isTrue();
			if (inline) {
				assertThatThrownBy(() -> attempted.get().get(5, SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
			} else {
				assertThat(attempted.get().get(5, SECONDS)).isSameAs(owner);
			}
			assertThat(borrow(pool, key)).isSameAs(owner);
		} finally {
			if (!inline) { workers.shutdownNow(); }
		}
	}

	@Test
	void comparingAKeyCanInitiateShutdownWhileAnotherRegistrationIsWaiting() throws Exception {
		final Key key = new Key();
		final Session owner = session();
		final Session late = session();
		final ExecutorService registering = Executors.newSingleThreadExecutor();
		final ExecutorService closing = Executors.newSingleThreadExecutor();
		final AtomicReference<Thread> worker = new AtomicReference<>();
		final AtomicReference<CompletableFuture<Throwable>> registration = new AtomicReference<>();
		final AtomicReference<CompletableFuture<Void>> shutdown = new AtomicReference<>();
		try (var pool = BatchTransportExecutor.<Key>builder().withDefaultPoolConfiguration(SETTINGS).build().registerSession(key, owner)) {
			key.onComparison = () -> {
				registration.set(CompletableFuture.supplyAsync(() -> {
					worker.set(Thread.currentThread());
					return catchThrowable(() -> pool.registerSession(key, late));
				}, registering));
				awaitRegistrationOnThisLookup(worker);
				// Bound a lock-order regression. Calling shutdown on this thread directly would
				// prevent us from releasing the key comparison if the registrar kept the facade lock.
				try { shutdown.set(closing.submit(pool::shutdown).get(5, SECONDS)); }
				catch (Exception failure) { throw new AssertionError(failure); }
				assertThat(shutdown.get()).isNotDone();
			};
			assertThat(borrow(pool, key)).isSameAs(owner);
			assertThat(registration.get().get(5, SECONDS)).isInstanceOf(BatchTransportException.class).hasMessageContaining("shutdown");
			shutdown.get().get(5, SECONDS);
		} finally {
			registering.shutdownNow();
			closing.shutdownNow();
		}
	}

	private static void awaitRegistrationOnThisLookup(final AtomicReference<Thread> worker) {
		final long end = System.nanoTime() + SECONDS.toNanos(5);
		while (System.nanoTime() < end) {
			final Thread registering = worker.get();
			if (registering != null && registering.getState() == Thread.State.BLOCKED) {
				for (StackTraceElement frame : registering.getStackTrace()) {
					if (frame.getClassName().equals(BatchTransportEngine.class.getName()) && frame.getMethodName().equals("tryRegister")) { return; }
				}
			}
			Thread.yield();
		}
		throw new AssertionError("The competing registration did not reach the engine lock");
	}

	@Test
	void comparingAnEqualKeyCannotAdvanceAnotherBorrowersTurn() throws Exception {
		final Key original = new Key();
		final Key equal = new Key();
		final Session first = session();
		final Session second = session();
		try (var pool = BatchTransportExecutor.<Key>builder().withDefaultPoolConfiguration(SETTINGS).build()) {
			pool.registerSession(original, first).registerSession(original, second);
			final Session previous = borrow(pool, original);
			final AtomicReference<Throwable> refused = new AtomicReference<>();
			equal.onEquality = () -> refused.set(catchThrowable(() -> borrow(pool, original)));
			final Session next = borrow(pool, equal);
			assertThat(refused.get()).isInstanceOf(IllegalStateException.class);
			assertThat(next).isNotSameAs(previous);
			assertThat(borrow(pool, original)).isSameAs(previous);
		}
	}

	@Test
	void lookupCannotRetireAnAddressedMemberOrBlockAnIndependentShutdown() throws Exception {
		final Key key = new Key();
		final Session member = session();
		final var engine = new BatchTransportEngine<Key>(SETTINGS);
		final var target = BatchTransportExecutor.<String>builder().build();
		try {
			engine.register(key, member, SETTINGS);
			final var selected = engine.select(key, member, null, null);
			final AtomicReference<Throwable> removal = new AtomicReference<>();
			final AtomicReference<Throwable> waiting = new AtomicReference<>();
			key.onComparison = () -> {
				removal.set(catchThrowable(() -> engine.shutdownPool(member)));
				waiting.set(catchThrowable(target::close));
			};
			assertThat(engine.select(key, member, null, null).getSession()).isSameAs(member);
			assertThat(removal.get()).isInstanceOf(IllegalStateException.class);
			assertThat(waiting.get()).isInstanceOf(IllegalStateException.class);
			assertThat(target.isShutdown()).isFalse();
			assertThat(selected.isCurrent()).isTrue();
			engine.shutdownPool(member).get(5, SECONDS);
			assertThat(selected.isCurrent()).isFalse();
			engine.register(key, member, SETTINGS);
			assertThat(selected.isCurrent()).isFalse();
			assertThat(engine.select(key, member, null, null).getSession()).isSameAs(member);
		} finally {
			engine.shutdown().get(5, SECONDS);
			target.close();
		}
	}

	@Test
	void aThrowingComparisonCannotLeaveASelectableButUnaddressableMember() throws Exception {
		final Key key = new Key();
		final Session existing = session();
		final Session joining = session();
		final var engine = new BatchTransportEngine<Key>(PoolSettings.from(SETTINGS));
		final var registration = new ResourceClusterAndPoolKey<Object, Session>(key, joining);
		final AssertionError failure = new AssertionError("comparison after publication");
		try {
			engine.register(key, existing, SETTINGS);
			// A user key can still throw even when its equality and hash remain stable.
			key.whenCompared = () -> {
				if (engine.getSmtpConnectionPool().isPoolRegistered(registration)) { throw failure; }
			};
			final Throwable result = catchThrowable(() -> engine.register(key, joining, SETTINGS));
			key.whenCompared = null;
			if (result != null) {
				assertThat(result).isSameAs(failure);
				assertThat(engine.poolMembers(key)).containsOnlyKeys(existing);
				assertThat(engine.getSmtpConnectionPool().isPoolRegistered(registration)).isFalse();
				engine.register(key, joining, SETTINGS);
			}
			assertThat(engine.poolMembers(key)).containsOnlyKeys(existing, joining);
			assertThat(engine.select(key, joining, null, null).getSession()).isSameAs(joining);
		} finally {
			engine.shutdown().get(5, SECONDS);
		}
	}

	@Test
	void anEscapingComparisonFailureAllowsAnUnchangedRetry() throws Exception {
		final Key key = new Key();
		final Session member = session();
		final var engine = new BatchTransportEngine<Key>(PoolSettings.from(SETTINGS));
		final AssertionError failure = new AssertionError("cluster comparison");
		try {
			key.whenCompared = () -> {
				if (engine.getSmtpConnectionPool().isClusterRegistered(key)) { throw failure; }
			};
			assertThatThrownBy(() -> engine.register(key, member, SETTINGS)).isSameAs(failure);
			key.whenCompared = null;
			assertThat(PoolCallbackScope.isActive()).isFalse();
			assertThat(engine.poolMembers(key)).isEmpty();
			engine.register(key, member, SETTINGS);
			assertThat(engine.select(key, member, null, null).getSession()).isSameAs(member);
		} finally {
			engine.shutdown().get(5, SECONDS);
		}
	}

	private static Session borrow(final BatchTransportExecutor<Key> pool, final Key key) {
		return pool.execute(key, (session, transport) -> session);
	}

	private static Session session() throws Exception {
		final Session session = mock(Session.class);
		final Transport transport = mock(Transport.class);
		when(session.getProperties()).thenReturn(new Properties());
		when(session.getTransport()).thenReturn(transport);
		when(transport.isConnected()).thenReturn(true);
		return session;
	}

	private static final class Key {
		private Runnable onComparison;
		private Runnable onEquality;
		private Runnable whenCompared;

		@Override
		public int hashCode() {
			if (onComparison != null) {
				final Runnable action = onComparison;
				onComparison = null;
				action.run();
			}
			if (whenCompared != null) {
				final Runnable action = whenCompared;
				whenCompared = null;
				try { action.run(); } finally { whenCompared = action; }
			}
			return 17;
		}

		@Override
		public boolean equals(final Object other) {
			if (onEquality != null) {
				final Runnable action = onEquality;
				onEquality = null;
				action.run();
			}
			return other instanceof Key;
		}
	}
}
