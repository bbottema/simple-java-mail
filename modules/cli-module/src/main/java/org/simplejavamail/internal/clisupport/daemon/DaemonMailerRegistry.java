package org.simplejavamail.internal.clisupport.daemon;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.clisupport.CliMailerProfile;
import org.simplejavamail.internal.clisupport.MailerProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Reuses daemon-owned Mailers without allowing incompatible configurations to share one.
 * A {@link CliMailerProfile} selects a bounded cache entry, a construction future prevents duplicate Mailer creation,
 * and leases keep an entry alive while a command is using it. Idle, capacity, and shutdown retirement all converge on
 * one close-once path so batch executors and SMTP connection pools are released with their Mailer.
 */
final class DaemonMailerRegistry implements MailerProvider {
	private static final Logger LOGGER = LoggerFactory.getLogger(DaemonMailerRegistry.class);
	private static final int DEFAULT_MAX_ENTRIES = 16;
	private static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofMinutes(15);

	private final ConcurrentHashMap<CliMailerProfile, Entry> entries = new ConcurrentHashMap<>();
	// Includes entries removed from lookup while their construction or close is still pending.
	private final ConcurrentHashMap<Entry, CliMailerProfile> ownedEntries = new ConcurrentHashMap<>();
	private final Object entryCreationLock = new Object();
	private final Object shutdownGate = new Object();
	private final Semaphore capacity;
	private final long idleNanos;
	private final LongSupplier nanoTime;
	private final ScheduledExecutorService reaper;
	private final AtomicBoolean closed = new AtomicBoolean();
	private final AtomicInteger closeFailures = new AtomicInteger();
	private CompletableFuture<Void> shutdownCompletion;

	DaemonMailerRegistry() {
		this(Integer.getInteger("simplejavamail.cli.daemon.max-mailers", DEFAULT_MAX_ENTRIES),
				Duration.ofMillis(Long.getLong("simplejavamail.cli.daemon.mailer-idle-millis",
						DEFAULT_IDLE_TIMEOUT.toMillis())));
	}

	DaemonMailerRegistry(final int maximumEntries, final Duration idleTimeout) {
		this(maximumEntries, idleTimeout, System::nanoTime);
	}

	DaemonMailerRegistry(final int maximumEntries, final Duration idleTimeout, final LongSupplier nanoTime) {
		this.nanoTime = nanoTime;
		if (maximumEntries < 1 || maximumEntries > 256 || idleTimeout.isNegative()) {
			throw new IllegalArgumentException("Invalid daemon Mailer registry limits");
		}
		capacity = new Semaphore(maximumEntries);
		idleNanos = idleTimeout.toNanos();
		reaper = Executors.newSingleThreadScheduledExecutor(runnable -> {
			final Thread thread = new Thread(runnable, "sjm-daemon-mailer-reaper");
			thread.setDaemon(true);
			return thread;
		});
		reaper.scheduleWithFixedDelay(this::retireExpiredEntries, 30, 30, TimeUnit.SECONDS);
	}

	@Override
	public Lease acquire(@NotNull final CliMailerProfile profile, @NotNull final Supplier<Mailer> factory) {
		while (!closed.get()) {
			final EntryRegistration registration = registerEntry(profile);
			constructMailerIfNeeded(profile, registration, factory);
			final Mailer mailer = awaitMailerConstruction(registration.entry());
			if (registration.entry().acquire()) {
				return lease(registration.entry(), mailer);
			}
		}
		throw shuttingDown();
	}

	@Override
	public Optional<Lease> tryAcquireExisting(@NotNull final CliMailerProfile profile) {
		synchronized (shutdownGate) {
			assertOpen();
			final Entry entry = entries.get(profile);
			final Mailer mailer = entry == null ? null : entry.acquireReady();
			return mailer == null ? Optional.empty() : Optional.of(lease(entry, mailer));
		}
	}

	private EntryRegistration registerEntry(final CliMailerProfile profile) {
		assertOpen();
		final Entry existing = entries.get(profile);
		if (existing != null) {
			return new EntryRegistration(existing, false);
		}
		synchronized (entryCreationLock) {
			assertOpen();
			final Entry competingEntry = entries.get(profile);
			if (competingEntry != null) {
				return new EntryRegistration(competingEntry, false);
			}
			if (!reserveCapacityOrRetireOldest()) {
				throw new DaemonOverloadedException("Daemon Mailer profile limit reached");
			}
			synchronized (shutdownGate) {
				if (closed.get()) {
					capacity.release();
					throw shuttingDown();
				}
				final Entry registered = new Entry(nanoTime);
				ownedEntries.put(registered, profile);
				entries.put(profile, registered);
				return new EntryRegistration(registered, true);
			}
		}
	}

	private void constructMailerIfNeeded(final CliMailerProfile profile, final EntryRegistration registration,
			final Supplier<Mailer> factory) {
		if (!registration.newlyRegistered()) {
			return;
		}
		final Entry entry = registration.entry();
		try {
			entry.publish(Objects.requireNonNull(factory.get(), "Mailer factory returned null"));
		} catch (Throwable failure) {
			entry.mailer.completeExceptionally(failure);
			if (entries.remove(profile, entry)) {
				capacity.release();
			}
			completeClose(entry, null);
		}
		if (closed.get()) {
			retire(profile, entry);
		}
	}

	private static Mailer awaitMailerConstruction(final Entry entry) {
		try {
			return entry.mailer.join();
		} catch (CompletionException e) {
			final Throwable cause = e.getCause();
			if (cause instanceof RuntimeException runtimeException) {
				throw runtimeException;
			}
			throw new IllegalStateException("Unable to construct daemon Mailer", cause);
		}
	}

	private static Lease lease(final Entry entry, final Mailer mailer) {
		return new Lease() {
			private final AtomicBoolean released = new AtomicBoolean();

			@Override
			public Mailer mailer() {
				return mailer;
			}

			@Override
			public void close() {
				if (released.compareAndSet(false, true)) {
					entry.release();
				}
			}
		};
	}

	private void assertOpen() {
		if (closed.get()) {
			throw shuttingDown();
		}
	}

	private static DaemonOverloadedException shuttingDown() {
		return new DaemonOverloadedException("Daemon Mailer registry is shutting down");
	}

	int entryCount() {
		return entries.size();
	}

	int activeLeaseCount() {
		return entries.values().stream().mapToInt(Entry::activeLeaseCount).sum();
	}

	int closeFailureCount() {
		return closeFailures.get();
	}

	private boolean reserveCapacityOrRetireOldest() {
		if (capacity.tryAcquire()) {
			return true;
		}
		retireOldestIdle();
		return capacity.tryAcquire();
	}

	private void retireExpiredEntries() {
		if (idleNanos == 0) {
			return;
		}
		final long now = nanoTime.getAsLong();
		for (final Map.Entry<CliMailerProfile, Entry> candidate : entries.entrySet()) {
			final Entry entry = candidate.getValue();
			if (entry.retireIfExpired(now, idleNanos)) {
				removeRetired(candidate.getKey(), entry);
			}
		}
	}

	private void retireOldestIdle() {
		final long now = nanoTime.getAsLong();
		entries.entrySet().stream()
				.map(entry -> new EvictionCandidate(entry.getKey(), entry.getValue(), entry.getValue().idleAge(now)))
				.sorted(Comparator.comparingLong(EvictionCandidate::idleNanos).reversed())
				.anyMatch(candidate -> retire(candidate.profile(), candidate.entry()));
	}

	private boolean retire(final CliMailerProfile profile, final Entry entry) {
		return entry.retire() && removeRetired(profile, entry);
	}

	private boolean removeRetired(final CliMailerProfile profile, final Entry entry) {
		if (entries.remove(profile, entry)) {
			capacity.release();
			closeWhenConstructed(entry);
			return true;
		}
		return false;
	}

	private void forceRetire(final CliMailerProfile profile, final Entry entry) {
		forceRetire(profile, entry, Runnable::run);
	}

	private void forceRetire(final CliMailerProfile profile, final Entry entry, final Executor closeExecutor) {
		if (entry.forceRetire() && entries.remove(profile, entry)) {
			capacity.release();
			closeWhenConstructed(entry, closeExecutor);
		}
	}

	private void closeWhenConstructed(final Entry entry) {
		closeWhenConstructed(entry, Runnable::run);
	}

	private void closeWhenConstructed(final Entry entry, final Executor closeExecutor) {
		entry.mailer.whenComplete((mailer, failure) -> {
			if (mailer == null) {
				completeClose(entry, null);
				return;
			}
			if (!entry.startClose()) {
				return;
			}
			try {
				closeExecutor.execute(() -> closeMailer(entry, mailer));
			} catch (RuntimeException unavailableCloser) {
				completeClose(entry, unavailableCloser);
			}
		});
	}

	private void closeMailer(final Entry entry, final Mailer mailer) {
		try {
			mailer.close();
			completeClose(entry, null);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			recordCloseFailure(entry);
			observeInterruptedClose(entry, mailer, interrupted);
			LOGGER.warn("A cached daemon Mailer close was interrupted; remaining Mailers will still be retired");
		} catch (Exception failure) {
			completeClose(entry, failure);
			LOGGER.warn("A cached daemon Mailer could not be closed cleanly; remaining Mailers will still be retired");
		} catch (Error failure) {
			completeClose(entry, failure);
			throw failure;
		}
	}

	private void observeInterruptedClose(final Entry entry, final Mailer mailer, final InterruptedException interrupted) {
		try {
			// Interruption ends only close()'s wait. Its detached observation still follows the same owned cleanup operation.
			mailer.closeAsync().whenComplete((ignored, cleanupFailure) ->
					completeClose(entry, cleanupFailure == null ? interrupted : cleanupFailure));
		} catch (RuntimeException | Error observationFailure) {
			completeClose(entry, observationFailure);
		}
	}

	private void recordCloseFailure(final Entry entry) {
		if (entry.closeFailureRecorded.compareAndSet(false, true)) { closeFailures.incrementAndGet(); }
	}

	private void completeClose(final Entry entry, final Throwable failure) {
		if (!entry.closeCompleted.compareAndSet(false, true)) { return; }
		if (failure != null) { recordCloseFailure(entry); }
		ownedEntries.remove(entry);
		if (failure == null) {
			entry.closed.complete(null);
		} else {
			entry.closed.completeExceptionally(failure);
		}
	}

	@Override
	public void close() {
		closeWithin(Duration.ofSeconds(30));
	}

	void closeAfterExecutorDrain() {
		closeWithin(Duration.ZERO);
	}

	/** Initiates each remaining close without running Mailer code on the daemon's shutdown controller. */
	CompletableFuture<Void> closeAfterExecutorDrainAsync() {
		final List<Map.Entry<Entry, CliMailerProfile>> retiring;
		synchronized (shutdownGate) {
			if (closed.get()) { return shutdownCompletion; }
			retiring = freezeForShutdown();
		}
		reaper.shutdownNow();
		for (Map.Entry<Entry, CliMailerProfile> entry : retiring) {
			forceRetire(entry.getValue(), entry.getKey(), DaemonMailerRegistry::startShutdownClose);
		}
		return shutdownCompletion;
	}

	private static void startShutdownClose(final Runnable close) {
		// The frozen ownership set bounds fan-out to one attempt per entry; a blocked close cannot starve another entry.
		final Thread thread = new Thread(close, "sjm-daemon-mailer-close");
		thread.setDaemon(true);
		thread.start();
	}

	/** The short publication gate cannot be held by an idle Mailer's blocking close. */
	private List<Map.Entry<Entry, CliMailerProfile>> freezeForShutdown() {
		closed.set(true);
		final List<Map.Entry<Entry, CliMailerProfile>> retiring = new ArrayList<>(ownedEntries.entrySet());
		shutdownCompletion = CompletableFuture.allOf(retiring.stream().map(entry -> entry.getKey().closed)
				.toArray(CompletableFuture<?>[]::new));
		return retiring;
	}

	private void closeWithin(final Duration drainTimeout) {
		synchronized (shutdownGate) {
			if (closed.get()) { return; }
			freezeForShutdown();
		}
		reaper.shutdownNow();
		final long deadline = nanoTime.getAsLong() + drainTimeout.toNanos();
		awaitActiveLeasesUntil(deadline);
		forceRetireAllEntries();
	}

	private void awaitActiveLeasesUntil(final long deadline) {
		while (hasActiveLeasesBefore(deadline)) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
	}

	private boolean hasActiveLeasesBefore(final long deadline) {
		return activeLeaseCount() > 0 && nanoTime.getAsLong() - deadline < 0;
	}

	private void forceRetireAllEntries() {
		for (final Map.Entry<CliMailerProfile, Entry> entry : new ArrayList<>(entries.entrySet())) {
			forceRetire(entry.getKey(), entry.getValue());
		}
	}

	private record EntryRegistration(Entry entry, boolean newlyRegistered) {
	}

	/** Freeze ordering before retirement checks; concurrent leases can update an entry's live timestamp. */
	private record EvictionCandidate(CliMailerProfile profile, Entry entry, long idleNanos) {
	}

	/** Coordinates construction, leasing, retirement, and close-once state for one cached Mailer. */
	private static final class Entry {
		private final CompletableFuture<Mailer> mailer = new CompletableFuture<>();
		private final CompletableFuture<Void> closed = new CompletableFuture<>();
		private final AtomicBoolean closeCompleted = new AtomicBoolean();
		private final AtomicBoolean closeFailureRecorded = new AtomicBoolean();
		private int active;
		private boolean retired;
		private boolean closeStarted;
		private final LongSupplier nanoTime;
		private volatile long lastUsedNanos;

		private Entry(final LongSupplier nanoTime) {
			this.nanoTime = nanoTime;
		}

		private void publish(final Mailer ready) {
			// Start the idle interval before readers see success. A late close can run inline on completion.
			lastUsedNanos = nanoTime.getAsLong();
			mailer.complete(ready);
		}

		private synchronized boolean acquire() {
			if (retired) {
				return false;
			}
			active++;
			lastUsedNanos = nanoTime.getAsLong();
			return true;
		}

		private synchronized Mailer acquireReady() {
			if (retired || closeStarted || !mailer.isDone() || mailer.isCompletedExceptionally() || mailer.isCancelled()) {
				return null;
			}
			final Mailer ready = mailer.getNow(null);
			if (ready == null) { return null; }
			active++;
			lastUsedNanos = nanoTime.getAsLong();
			return ready;
		}

		private synchronized void release() {
			if (active <= 0) {
				throw new IllegalStateException("Daemon Mailer lease released twice");
			}
			active--;
			lastUsedNanos = nanoTime.getAsLong();
		}

		/** A busy or unfinished entry can become eligible later, after the entries already idle at this scan. */
		private synchronized long idleAge(final long now) {
			return canRetire() ? now - lastUsedNanos : Long.MIN_VALUE;
		}

		private synchronized boolean retireIfExpired(final long now, final long timeout) {
			// Check readiness before reading the initial timestamp. The creator publishes without this lock.
			return idleAge(now) > timeout && retire();
		}

		private boolean canRetire() {
			return !retired && active == 0 && mailer.isDone() && !mailer.isCompletedExceptionally();
		}

		private synchronized boolean retire() {
			if (!canRetire()) {
				return false;
			}
			retired = true;
			return true;
		}

		private synchronized boolean forceRetire() {
			if (retired) {
				return false;
			}
			retired = true;
			return true;
		}

		private synchronized boolean startClose() {
			if (closeStarted) {
				return false;
			}
			closeStarted = true;
			return true;
		}

		private synchronized int activeLeaseCount() {
			return active;
		}
	}
}
