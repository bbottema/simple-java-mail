package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.clisupport.CliMailerProfile;
import org.simplejavamail.internal.clisupport.MailerProvider;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DaemonMailerRegistryTest {
	@Test
	void constructionThatFinishesAfterShutdownIsRetiredAndCannotPublish() throws Exception {
		final Mailer mailer = mock(Mailer.class);
		final CliMailerProfile profile = CliMailerProfile.create(ConfigLoader.builder().load(), List.of(), new byte[32]);
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ofMinutes(1));
		final CountDownLatch factoryEntered = new CountDownLatch(1);
		final CountDownLatch releaseFactory = new CountDownLatch(1);
		final ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			final Future<?> acquisition = executor.submit(() -> {
				try (MailerProvider.Lease ignored = registry.acquire(profile, () -> {
					factoryEntered.countDown();
					try {
						releaseFactory.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(e);
					}
					return mailer;
				})) {
					// Closing the registry while construction is blocked must prevent this lease from publishing.
				}
			});
			assertThat(factoryEntered.await(5, TimeUnit.SECONDS)).isTrue();
			registry.close();
			releaseFactory.countDown();
			assertThatThrownBy(() -> acquisition.get(5, TimeUnit.SECONDS))
					.isInstanceOf(ExecutionException.class)
					.hasCauseInstanceOf(DaemonOverloadedException.class);
		} finally {
			releaseFactory.countDown();
			registry.close();
			executor.shutdownNow();
		}
		verify(mailer, times(1)).close();
	}

	@Test
	void concurrentFirstUsePublishesExactlyOneMailer() throws Exception {
		final Mailer mailer = mock(Mailer.class);
		final AtomicInteger constructions = new AtomicInteger();
		final CliMailerProfile profile = profile("shared");
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ofMinutes(1));
		final ExecutorService executor = Executors.newFixedThreadPool(8);
		final CountDownLatch start = new CountDownLatch(1);
		try {
			final List<Future<Mailer>> acquisitions = IntStream.range(0, 24)
					.mapToObj(ignored -> executor.submit(() -> {
						start.await();
						try (MailerProvider.Lease lease = registry.acquire(profile, () -> {
							constructions.incrementAndGet();
							return mailer;
						})) {
							return lease.mailer();
						}
					}))
					.toList();
			start.countDown();
			for (Future<Mailer> acquisition : acquisitions) {
				assertThat(acquisition.get(5, TimeUnit.SECONDS)).isSameAs(mailer);
			}
			assertThat(constructions).hasValue(1);
		} finally {
			start.countDown();
			executor.shutdownNow();
			registry.close();
		}
		verify(mailer, times(1)).close();
	}

	@Test
	void capacityEvictsOnlyIdleProfilesAndRejectsWhenEveryEntryIsActive() throws Exception {
		final Mailer firstMailer = mock(Mailer.class);
		final Mailer secondMailer = mock(Mailer.class);
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ofMinutes(1));
		try {
			try (MailerProvider.Lease active = registry.acquire(profile("active"), () -> firstMailer)) {
				assertThatThrownBy(() -> registry.acquire(profile("blocked"), () -> secondMailer))
						.isInstanceOf(DaemonOverloadedException.class)
						.hasMessageContaining("limit");
				verify(firstMailer, never()).close();
			}
			try (MailerProvider.Lease replacement = registry.acquire(profile("replacement"), () -> secondMailer)) {
				assertThat(replacement.mailer()).isSameAs(secondMailer);
			}
			verify(firstMailer, times(1)).close();
		} finally {
			registry.close();
		}
		verify(secondMailer, times(1)).close();
	}

	@Test
	void idleSweepRetiresOnlyExpiredUnleasedMailers() throws Exception {
		final Mailer expiredMailer = mock(Mailer.class);
		final Mailer freshMailer = mock(Mailer.class);
		final Mailer activeMailer = mock(Mailer.class);
		final CliMailerProfile expired = profile("sweep-expired");
		final CliMailerProfile fresh = profile("sweep-fresh");
		final CliMailerProfile active = profile("sweep-active");
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(3, Duration.ofMinutes(1));
		try {
			try (MailerProvider.Lease ignored = registry.acquire(expired, () -> expiredMailer)) { }
			try (MailerProvider.Lease ignored = registry.acquire(fresh, () -> freshMailer)) { }
			try (MailerProvider.Lease held = registry.acquire(active, () -> activeMailer)) {
				final long now = System.nanoTime();
				setLastUsed(registry, expired, now - Duration.ofHours(1).toNanos());
				setLastUsed(registry, fresh, now + Duration.ofHours(1).toNanos());
				setLastUsed(registry, active, now - Duration.ofHours(1).toNanos());
				runIdleSweep(registry);

				verify(expiredMailer, times(1)).close();
				verify(freshMailer, never()).close();
				verify(activeMailer, never()).close();
				assertThat(registry.entryCount()).isEqualTo(2);
				assertThat(registry.tryAcquireExisting(expired)).isEmpty();
				try (MailerProvider.Lease retained = registry.tryAcquireExisting(fresh).orElseThrow()) {
					assertThat(retained.mailer()).isSameAs(freshMailer);
				}
				try (MailerProvider.Lease retained = registry.tryAcquireExisting(active).orElseThrow()) {
					assertThat(retained.mailer()).isSameAs(activeMailer);
				}
				assertThat(held.mailer()).isSameAs(activeMailer);
			}
		} finally {
			registry.close();
		}
		verify(expiredMailer, times(1)).close();
		verify(freshMailer, times(1)).close();
		verify(activeMailer, times(1)).close();
	}

	@Test
	void zeroIdleTimeoutDisablesTheIdleSweep() throws Exception {
		final Mailer mailer = mock(Mailer.class);
		final CliMailerProfile profile = profile("sweep-disabled");
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ZERO);
		try {
			try (MailerProvider.Lease ignored = registry.acquire(profile, () -> mailer)) { }
			setLastUsed(registry, profile, System.nanoTime() - Duration.ofHours(1).toNanos());
			runIdleSweep(registry);
			verify(mailer, never()).close();
			assertThat(registry.entryCount()).isEqualTo(1);
			try (MailerProvider.Lease retained = registry.tryAcquireExisting(profile).orElseThrow()) {
				assertThat(retained.mailer()).isSameAs(mailer);
			}
		} finally {
			registry.close();
		}
		verify(mailer, times(1)).close();
	}

	@Test
	void postDrainShutdownForceRetiresAStillLeasedMailerAndRejectsNewWork() throws Exception {
		final Mailer mailer = mock(Mailer.class);
		final CliMailerProfile profile = profile("forced-shutdown");
		final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ofMinutes(1));
		final MailerProvider.Lease lease = registry.acquire(profile, () -> mailer);

		registry.closeAfterExecutorDrain();

		verify(mailer, times(1)).close();
		assertThatThrownBy(() -> registry.acquire(profile, () -> mailer))
				.isInstanceOf(DaemonOverloadedException.class)
				.hasMessageContaining("shutting down");
		lease.close();
	}

	@Test
	void idleSweepStartsAtPublicationAndRestartsWhenTheLastLeaseReturns() throws Exception {
		final var now = new AtomicLong(100);
		final var first = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var profile = profile("slow");
		try (var registry = new DaemonMailerRegistry(1, Duration.ofNanos(10), now::get)) {
			beforeFirstLease(registry, profile, first.mailer, first.mailer, () -> {
				now.addAndGet(12); // The factory outlasts the idle timeout.
				runIdleSweep(registry);
				assertThat(registry.tryAcquireExisting(profile)).isEmpty();
				assertThat(registry.entryCount()).isOne();
				return null;
			}, () -> {
				runIdleSweep(registry);
				assertThat(first.closeCalls).hasValue(0);
				now.addAndGet(10);
				runIdleSweep(registry);
				assertThat(first.closeCalls).hasValue(0);
				try (var peer = registry.tryAcquireExisting(profile).orElseThrow()) {
					assertThat(peer.mailer()).isSameAs(first.mailer);
					now.incrementAndGet();
					runIdleSweep(registry);
					assertThat(first.closeCalls).hasValue(0);
				}
				now.addAndGet(10);
				runIdleSweep(registry);
				assertThat(first.closeCalls).hasValue(0);
				return null;
			});
			now.addAndGet(11);
			runIdleSweep(registry);
			assertThat(first.closeCalls).hasValue(1);
		}
		assertThat(first.closeCalls).hasValue(1);
	}

	@ParameterizedTest
	@CsvSource({"true, false", "false, false", "true, true", "false, true"})
	void capacityComparesTimeSincePublicationWithTimeSinceRelease(final boolean releaseFirst,
			final boolean rollover) throws Exception {
		final var now = new AtomicLong(rollover ? Long.MAX_VALUE - 11 : 100);
		final var slow = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var peer = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var incoming = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var replacement = new DaemonMailerRegistryShutdownTest.CloseFixture();
		try (var registry = new DaemonMailerRegistry(2, Duration.ZERO, now::get);
		     var lease = registry.acquire(profile("peer"), () -> peer.mailer)) {
			final var expectedLease = releaseFirst ? slow.mailer : replacement.mailer;
			beforeFirstLease(registry, profile("slow"), slow.mailer, expectedLease, () -> {
				now.addAndGet(10);
				if (releaseFirst) {
					lease.close();
					now.addAndGet(2);
				}
				return null;
			}, () -> {
				if (!releaseFirst) {
					now.addAndGet(2);
					lease.close();
				}
				now.incrementAndGet();
				registry.acquire(profile("incoming"), () -> incoming.mailer).close();
				assertThat(slow.closeCalls).as("newly published Mailer").hasValue(releaseFirst ? 0 : 1);
				assertThat(peer.closeCalls).as("released peer").hasValue(releaseFirst ? 1 : 0);
				assertThat(registry.entryCount()).isEqualTo(2);
				return null;
			});
			assertThat(registry.activeLeaseCount()).isZero();
			assertThat(incoming.closeCalls).hasValue(0);
		}
		assertThat(slow.closeCalls).hasValue(1);
		assertThat(peer.closeCalls).hasValue(1);
		assertThat(incoming.closeCalls).hasValue(1);
		assertThat(replacement.closeCalls).hasValue(releaseFirst ? 0 : 1);
	}

	/** Pause the creator in its completion handoff so another command can run before the creator takes its lease. */
	private static void beforeFirstLease(final DaemonMailerRegistry registry, final CliMailerProfile profile,
			final Mailer mailer, final Mailer expectedLease,
			final Callable<Void> building, final Callable<Void> published) throws Exception {
		final var started = new CountDownLatch(1);
		final var finish = new CompletableFuture<Mailer>();
		final var resume = new CompletableFuture<Void>();
		final var holdsEntry = new CompletableFuture<Boolean>();
		final var attempts = new AtomicInteger();
		final var acquisition = new FutureTask<>(() -> {
			try (var lease = registry.acquire(profile, () -> {
				if (attempts.incrementAndGet() > 1) {
					return expectedLease;
				}
				started.countDown();
				return finish.join();
			})) {
				return lease.mailer();
			}
		});
		final Mailer acquired;
		new Thread(acquisition, "slow-factory").start();
		try {
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			final var entry = entryFor(registry, profile);
			final var future = entry.getClass().getDeclaredField("mailer");
			future.setAccessible(true);
			((CompletableFuture<?>) future.get(entry)).thenRun(() -> {
				holdsEntry.complete(Thread.holdsLock(entry));
				resume.join();
			});
			building.call();
			finish.complete(mailer);
			assertThat(holdsEntry.get(5, TimeUnit.SECONDS)).isFalse();
			published.call();
		} finally {
			finish.complete(mailer);
			resume.complete(null);
			acquired = acquisition.get(5, TimeUnit.SECONDS);
		}
		assertThat(acquired).isSameAs(expectedLease);
		assertThat(attempts).hasValue(expectedLease == mailer ? 1 : 2);
	}

	@Test
	void idleSweepRechecksAgeAfterTheLastLeaseReturns() throws Exception {
		final var now = new AtomicLong(100);
		final var first = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var peer = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var profile = profile("first");
		try (var registry = new DaemonMailerRegistry(2, Duration.ofNanos(10), now::get);
		     var lease = registry.acquire(profile, () -> first.mailer)) {
			registry.acquire(profile("peer"), () -> peer.mailer).close();
			now.set(120);
			releaseDuringScan(entryFor(registry, profile), lease, () -> {
				runIdleSweep(registry);
				return null;
			});
			assertThat(first.closeCalls).hasValue(0);
			assertThat(peer.closeCalls).hasValue(1);
			assertThat(registry.entryCount()).isOne();
			now.set(131);
			runIdleSweep(registry);
			assertThat(first.closeCalls).hasValue(1);
		}
		assertThat(first.closeCalls).hasValue(1);
		assertThat(peer.closeCalls).hasValue(1);
	}

	@Test
	void capacityScanSeesTheReleaseBeforeComparingIdleAges() throws Exception {
		final var now = new AtomicLong(100);
		final var first = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var peer = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var incoming = new DaemonMailerRegistryShutdownTest.CloseFixture();
		final var profile = profile("first");
		try (var registry = new DaemonMailerRegistry(2, Duration.ZERO, now::get);
		     var lease = registry.acquire(profile, () -> first.mailer)) {
			now.set(115);
			registry.acquire(profile("peer"), () -> peer.mailer).close();
			now.set(120);
			releaseDuringScan(entryFor(registry, profile), lease, () -> {
				registry.acquire(profile("incoming"), () -> incoming.mailer).close();
				return null;
			});
			assertThat(first.closeCalls).hasValue(0);
			assertThat(peer.closeCalls).hasValue(1);
			assertThat(registry.entryCount()).isEqualTo(2);
		}
		assertThat(first.closeCalls).hasValue(1);
		assertThat(peer.closeCalls).hasValue(1);
		assertThat(incoming.closeCalls).hasValue(1);
	}

	/** Return the actual lease under its entry monitor once the scanner is contending for that same monitor. */
	private static void releaseDuringScan(final Object entry, final MailerProvider.Lease lease,
			final Callable<Void> scan) throws Exception {
		final var action = new FutureTask<>(scan);
		final var scanner = new Thread(action, "registry-scan");
		synchronized (entry) {
			scanner.start();
			awaitEntryContention(scanner, entry);
			lease.close();
		}
		action.get(5, TimeUnit.SECONDS);
	}

	private static void awaitEntryContention(final Thread scanner, final Object entry) {
		final var threads = ManagementFactory.getThreadMXBean();
		final long start = System.nanoTime();
		while (scanner.isAlive() && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
			final var info = threads.getThreadInfo(scanner.getId());
			if (info != null && info.getThreadState() == Thread.State.BLOCKED
					&& info.getLockOwnerId() == Thread.currentThread().getId()
					&& info.getLockInfo().getIdentityHashCode() == System.identityHashCode(entry)) {
				return;
			}
			Thread.onSpinWait();
		}
		throw new AssertionError("Scanner did not contend for the leased entry");
	}

	@Test
	void capacityEvictsTheOldestIdleMailerAcrossClockRollover() throws Exception {
		final AtomicLong now = new AtomicLong(Long.MAX_VALUE);
		final Mailer oldest = mock(Mailer.class);
		final Mailer recent = mock(Mailer.class);
		try (var registry = new DaemonMailerRegistry(2, Duration.ZERO, now::get)) {
			registry.acquire(profile("oldest"), () -> oldest).close();
			now.incrementAndGet();
			registry.acquire(profile("recent"), () -> recent).close();
			registry.acquire(profile("incoming"), () -> mock(Mailer.class)).close();

			verify(oldest).close();
			verify(recent, never()).close();
		}
	}

	@Test
	void idleSweepMeasuresTheTimeSinceReleaseAtTheLowerClockLimit() throws Exception {
		final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 4);
		final Mailer mailer = mock(Mailer.class);
		try (var registry = new DaemonMailerRegistry(1, Duration.ofNanos(2), now::get)) {
			try (var lease = registry.acquire(profile("recent"), () -> mailer)) {
				now.addAndGet(5); // Release at Long.MIN_VALUE after holding the lease past its idle timeout.
			}
			now.incrementAndGet();
			runIdleSweep(registry);
			verify(mailer, never()).close();
			now.incrementAndGet();
			runIdleSweep(registry);
			verify(mailer, never()).close();
			now.incrementAndGet();
			runIdleSweep(registry);
			verify(mailer).close();
		}
	}

	@Test
	void synchronousShutdownKeepsItsLeaseGraceAcrossClockRollover() throws Exception {
		final long grace = Duration.ofSeconds(30).toNanos();
		final long start = Long.MAX_VALUE - grace / 2;
		final AtomicLong now = new AtomicLong();
		final AtomicLong elapsedAtClose = new AtomicLong();
		final Mailer mailer = mock(Mailer.class);
		doAnswer(call -> {
			elapsedAtClose.set(now.get() - start);
			return null;
		}).when(mailer).close();
		final var registry = new DaemonMailerRegistry(1, Duration.ZERO, () -> now.addAndGet(grace / 2));
		try (var held = registry.acquire(profile("active"), () -> mailer)) {
			now.set(start - grace / 2);
			registry.close();
			verify(mailer).close();
			assertThat(elapsedAtClose.get()).isEqualTo(grace);
		}
	}

	private static CliMailerProfile profile(final String hostSuffix) {
		final Properties properties = new Properties();
		properties.setProperty(ConfigLoader.Property.SMTP_HOST.key(), "smtp-" + hostSuffix + ".example.test");
		return CliMailerProfile.create(ConfigLoader.builder().withProperties(properties).load(), List.of(), new byte[32]);
	}

	/** Drive the exact method registered with the scheduler without waiting for its 30-second cadence. */
	static void runIdleSweep(final DaemonMailerRegistry registry) throws Exception {
		final Method sweep = DaemonMailerRegistry.class.getDeclaredMethod("retireExpiredEntries");
		sweep.setAccessible(true);
		sweep.invoke(registry);
	}

	/** Model elapsed or remaining idle time without sleeping or changing a process-wide clock. */
	static void setLastUsed(final DaemonMailerRegistry registry, final CliMailerProfile profile, final long value) throws Exception {
		final Object entry = entryFor(registry, profile);
		final Field lastUsed = entry.getClass().getDeclaredField("lastUsedNanos");
		lastUsed.setAccessible(true);
		lastUsed.setLong(entry, value);
	}

	private static Object entryFor(final DaemonMailerRegistry registry, final CliMailerProfile profile) throws Exception {
		final Field entries = DaemonMailerRegistry.class.getDeclaredField("entries");
		entries.setAccessible(true);
		final Object entry = ((Map<?, ?>) entries.get(registry)).get(profile);
		assertThat(entry).isNotNull();
		return entry;
	}
}
