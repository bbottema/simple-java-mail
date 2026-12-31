package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestLedgerTest {
	@Test
	void duplicateUuidAttachesToOneResultAndChangedContentIsRejected() {
		final RequestLedger ledger = new RequestLedger();
		final UUID session = UUID.randomUUID();
		final UUID requestId = UUID.randomUUID();
		final DaemonRequest original = new DaemonRequest(DaemonOperation.EXECUTE, session, requestId, Instant.now(),
				Path.of("work"), List.of("send", "--email:startingBlank"));

		final RequestLedger.Registration first = ledger.register(original);
		final RequestLedger.Registration duplicate = ledger.register(original);
		assertThat(first.newlyRegistered()).isTrue();
		assertThat(duplicate.newlyRegistered()).isFalse();
		assertThat(duplicate.result()).isSameAs(first.result());

		final DaemonRequest changed = new DaemonRequest(DaemonOperation.EXECUTE, session, requestId, Instant.now(),
				Path.of("work"), List.of("send", "--email:withSubject", "changed"));
		assertThatThrownBy(() -> ledger.register(changed))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("different content");
	}

	@Test
	void duplicateContentIncludesWorkingDirectoryAndArgumentBoundariesButIgnoresTimestamp() {
		final RequestLedger ledger = new RequestLedger();
		final UUID session = UUID.randomUUID();
		final UUID id = UUID.randomUUID();
		final Path work = Path.of("work");
		final List<String> arguments = List.of("send", "ab", "c");
		final var first = ledger.register(new DaemonRequest(DaemonOperation.EXECUTE, session, id, Instant.EPOCH, work, arguments));
		final var duplicate = ledger.register(new DaemonRequest(DaemonOperation.EXECUTE, session, id,
				Instant.EPOCH.plusSeconds(1), work, arguments));
		assertThat(duplicate.newlyRegistered()).isFalse();
		assertThat(duplicate.result()).isSameAs(first.result());
		for (DaemonRequest changed : List.of(
				new DaemonRequest(DaemonOperation.EXECUTE, session, id, Instant.EPOCH, Path.of("other"), arguments),
				new DaemonRequest(DaemonOperation.EXECUTE, session, id, Instant.EPOCH, work, List.of("send", "a", "bc")),
				new DaemonRequest(DaemonOperation.EXECUTE, session, id, Instant.EPOCH, work, List.of("send", "c", "ab")))) {
			assertThatThrownBy(() -> ledger.register(changed)).isInstanceOf(IllegalArgumentException.class);
		}
		assertThat(first.result()).isNotDone();
	}

	@Test
	void capacityEvictionCoversBothSidesOfTheAcceptedTimestampWindow() {
		capacityEviction(1);
		capacityEviction(0);
		capacityEviction(Long.MIN_VALUE);
		capacityEviction(Long.MAX_VALUE);
	}

	private static void capacityEviction(final long origin) {
		final AtomicLong nanoTime = new AtomicLong(origin);
		final RequestLedger ledger = new RequestLedger(nanoTime::get);
		final var first = ledger.register(request(UUID.randomUUID(), "first"));
		first.result().complete(CliExecutionResult.success("\u00eb\u266b", "\ud83d\udc64"));
		ledger.register(request(UUID.randomUUID(), "second")).result().complete(CliExecutionResult.success("abc", "def"));
		assertThat(ledger.retainedResultBytes()).isEqualTo(15); // 5 + 4 UTF-8 bytes for the first receipt, 6 for the second.
		for (int i = 2; i < 512; i++) {
			ledger.register(request(UUID.randomUUID(), "bounded-" + i)).result()
					.complete(CliExecutionResult.success("", ""));
		}

		assertThatThrownBy(() -> ledger.register(request(UUID.randomUUID(), "overflow")))
				.isInstanceOf(DaemonOverloadedException.class)
				.hasMessageContaining("ledger is full");

		nanoTime.addAndGet(DaemonProtocol.FRESHNESS.multipliedBy(2).toNanos());
		assertThatThrownBy(() -> ledger.register(request(UUID.randomUUID(), "still-protected")))
				.isInstanceOf(DaemonOverloadedException.class);

		nanoTime.incrementAndGet();
		assertThat(ledger.register(request(UUID.randomUUID(), "after-replay-window")).newlyRegistered()).isTrue();
		assertThat(ledger.pruneExpiredEntriesAndCount()).isEqualTo(512);
		assertThat(ledger.retainedResultBytes()).isEqualTo(6);
		assertThat(first.result().join().category()).isEqualTo(CliExitCode.SUCCESS);
	}

	@Test
	void capacitySkipsAPendingRequestToEvictAnEligibleResult() {
		final var now = new AtomicLong(Long.MAX_VALUE - 1);
		final var ledger = new RequestLedger(now::get);
		final var pending = request(UUID.randomUUID(), "pending");
		final var eligible = request(UUID.randomUUID(), "eligible");
		final var protectedRequest = request(UUID.randomUUID(), "recent");
		final var first = ledger.register(pending);
		final var second = ledger.register(eligible);
		final var observer = ledger.register(eligible);
		final var third = ledger.register(protectedRequest);
		for (int i = 3; i < 512; i++) {
			ledger.register(request(UUID.randomUUID(), "pending-" + i));
		}

		final var receipt = CliExecutionResult.success("paid", "");
		second.result().complete(receipt);
		now.addAndGet(DaemonProtocol.FRESHNESS.multipliedBy(2).toNanos() - 1);
		third.result().complete(CliExecutionResult.success("new", ""));
		final var incoming = request(UUID.randomUUID(), "incoming");
		assertThatThrownBy(() -> ledger.register(incoming)).isInstanceOf(DaemonOverloadedException.class);
		now.incrementAndGet();
		assertThatThrownBy(() -> ledger.register(incoming)).isInstanceOf(DaemonOverloadedException.class);
		assertThat(ledger.register(eligible).result()).isSameAs(second.result());
		assertThat(ledger.retainedResultBytes()).isEqualTo(7);

		now.incrementAndGet();
		assertThat(ledger.register(incoming).newlyRegistered()).isTrue();
		assertThat(ledger.pruneExpiredEntriesAndCount()).isEqualTo(512);
		assertThat(ledger.register(pending).result()).isSameAs(first.result()).isNotDone();
		assertThat(ledger.register(protectedRequest).result()).isSameAs(third.result());
		assertThat(ledger.retainedResultBytes()).isEqualTo(3);
		assertThat(observer.result().join()).isSameAs(receipt);
	}

	@Test
	void ordinaryExpiryStillReleasesCompletedIdentityAndOutputAfterFiveMinutes() {
		ordinaryExpiry(1);
		ordinaryExpiry(0);
		ordinaryExpiry(Long.MIN_VALUE);
		ordinaryExpiry(Long.MAX_VALUE);
	}

	private static void ordinaryExpiry(final long origin) {
		final AtomicLong nanoTime = new AtomicLong(origin);
		final RequestLedger ledger = new RequestLedger(nanoTime::get);
		final var original = request(UUID.randomUUID(), "expired");
		final var first = ledger.register(original);
		final var delayed = ledger.register(original);
		first.result().complete(CliExecutionResult.success("retained", ""));

		nanoTime.incrementAndGet();
		assertThat(ledger.register(original).result()).as("duplicate at origin %s", origin).isSameAs(first.result());
		nanoTime.set(origin + Duration.ofMinutes(5).toNanos());
		assertThat(ledger.pruneExpiredEntriesAndCount()).isEqualTo(1);
		nanoTime.incrementAndGet();
		assertThat(ledger.pruneExpiredEntriesAndCount()).isZero();
		assertThat(ledger.retainedResultBytes()).isZero();

		final var replacement = ledger.register(new DaemonRequest(original.operation(), original.sessionId(), original.requestId(),
				original.timestamp().plusSeconds(301), original.workingDirectory(), original.arguments()));
		assertThat(replacement.newlyRegistered()).isTrue();
		replacement.result().complete(CliExecutionResult.success("replacement", ""));
		assertThat(delayed.result()).isSameAs(first.result());
		assertThat(delayed.result().join().stdout()).isEqualTo("retained");
		assertThat(replacement.result().join().stdout()).isEqualTo("replacement");
	}

	@Test
	void outputPressureAtZeroRetainsTheIdentityAndTheEarlierObserversResult() {
		final RequestLedger ledger = new RequestLedger(() -> 0L);
		final var original = request(UUID.randomUUID(), "oldest");
		final var captured = ledger.register(original);
		final var output = CliExecutionResult.success("x".repeat(1024 * 1024), "");
		captured.result().complete(output);
		for (int i = 0; i < 8; i++) {
			ledger.register(request(UUID.randomUUID(), "extra-" + i)).result().complete(output);
		}

		assertThat(ledger.retainedResultBytes()).isEqualTo(8L * 1024 * 1024);
		final var later = ledger.register(original);
		assertThat(later.newlyRegistered()).isFalse();
		assertThat(later.result().join().category()).isEqualTo(CliExitCode.DAEMON_AMBIGUOUS);
		assertThat(captured.result().join()).isSameAs(output);
	}

	@Test
	void aPendingRequestOutlivesTheRetentionWindowAndDrainKeepsItsOwnResult() {
		final AtomicLong nanoTime = new AtomicLong(-Duration.ofMinutes(6).toNanos());
		final RequestLedger ledger = new RequestLedger(nanoTime::get);
		final var original = request(UUID.randomUUID(), "pending");
		final var pending = ledger.register(original);
		nanoTime.set(0);
		assertThat(ledger.register(original).result()).isSameAs(pending.result());

		final var ambiguous = new CliExecutionResult(CliExitCode.DAEMON_AMBIGUOUS, "", "unknown");
		ledger.completeIncomplete(ambiguous);
		assertThat(pending.result().complete(CliExecutionResult.success("late", ""))).isFalse();
		assertThat(ledger.register(original).result().join()).isSameAs(ambiguous);
		nanoTime.addAndGet(Duration.ofMinutes(5).toNanos() + 1);
		assertThat(ledger.pruneExpiredEntriesAndCount()).isZero();
		assertThat(ledger.retainedResultBytes()).isZero();
	}

	@Test
	void publicationCannotExpireBeforeTheLedgerAccountsForIt() throws Exception {
		final AtomicLong now = new AtomicLong(Duration.ofMinutes(6).toNanos());
		final RequestLedger ledger = new RequestLedger(now::get);
		final var original = request(UUID.randomUUID(), "publishing");
		final var first = ledger.register(original);
		final var receipt = CliExecutionResult.success("paid", "");
		final var writer = new FutureTask<>(() -> first.result().complete(receipt));

		// Hold back the retention callback after the result becomes visible to reply observers.
		synchronized (ledger) {
			new Thread(writer, "ledger-publisher").start();
			final long start = System.nanoTime();
			while (!first.result().isDone() && System.nanoTime() - start < SECONDS.toNanos(5)) {
				Thread.onSpinWait();
			}
			assertThat(first.result()).isDone();
			assertThat(writer).isNotDone();
			assertThat(ledger.retainedResultBytes()).isZero();
			assertThat(ledger.register(original).result()).isSameAs(first.result());
		}

		assertThat(writer.get(5, SECONDS)).isTrue();
		assertThat(ledger.retainedResultBytes()).isEqualTo(4);
		assertThat(ledger.register(original).result().join()).isSameAs(receipt);
		now.addAndGet(Duration.ofMinutes(5).toNanos() + 1);
		assertThat(ledger.pruneExpiredEntriesAndCount()).isZero();
		assertThat(ledger.retainedResultBytes()).isZero();
	}

	private static DaemonRequest request(final UUID requestId, final String subject) {
		return new DaemonRequest(DaemonOperation.EXECUTE, UUID.randomUUID(), requestId, Instant.now(), Path.of("work"),
				List.of("send", "--email:withSubject", subject));
	}
}
