package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import java.time.Duration;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;

import java.net.ConnectException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static testutil.MailerTestConfig.updateMailer;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;


/** Public construction/send regressions: an accepted Mailer must keep its Session's governance until it has drained. */
@Timeout(30)
class MailerSessionOwnershipTest {

	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void rejectedSecondOwnerLeavesPooledSyncAndAsyncSendingUnchanged(final boolean asynchronous) throws Exception {
		final State state = new State();
		final Session session = session(new Properties(), state);
		try (Mailer owner = builder(session, "owner-a").buildMailer()) {
			send(owner, asynchronous);
			final Properties before = (Properties) session.getProperties().clone();
			for (int attempt = 0; attempt < 2; attempt++) {
				assertThatThrownBy(() -> updateMailer(builder(session, "owner-b"), fixture -> fixture.withDebugConfig(SessionDebugConfig.builder().withEnabled(true).build())
						.withProxyConfig(fixture.getProxyConfig().toBuilder().withHost("unwanted-proxy.example.test").withPort(1080).build())).withProperty("mail.smtp.host", "unwanted.example.test").buildMailer())
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs to another Mailer")
						.hasMessageContaining("Properties object").hasMessageContaining("defaults, overrides and connection settings")
						.hasMessageContaining("Reuse the existing Mailer").hasMessageContaining("independent Properties");
				assertThat(session.getProperties()).isEqualTo(before);
				assertThat(session.getDebug()).isFalse();
			}
			send(owner, asynchronous);
			assertThat(state.senders).containsExactly("owner-a@example.test", "owner-a@example.test");
			assertThat(state.headers).containsExactly("owner-a", "owner-a");
		}
	}

	@Test
	void differentSessionsCannotShareAnOwnedPropertiesObject() throws Exception {
		final Properties properties = new Properties();
		final State state = new State();
		final Session first = session(properties, state);
		final Session second = session(properties, state);
		assertThat(first).isNotSameAs(second);
		assertThat(first.getProperties()).isSameAs(second.getProperties());
		try (Mailer owner = builder(first, "owner-a").buildMailer()) {
			final Properties before = (Properties) properties.clone();
			assertThatThrownBy(() -> builder(second, "owner-b").buildMailer()).isInstanceOf(IllegalArgumentException.class);
			assertThat(properties).isEqualTo(before);
			final State secondState = new State();
			try (Mailer independentOwner = builder(session(new Properties(), secondState), "owner-b").buildMailer()) {
				owner.sync().sendMail(email());
				assertThat(state.senders).containsExactly("owner-a@example.test");
				independentOwner.sync().sendMail(email());
				owner.async().sendMail(email()).getCompletion().get(5, SECONDS);
				assertThat(state.senders).containsExactly("owner-a@example.test", "owner-a@example.test");
				assertThat(secondState.senders).containsExactly("owner-b@example.test");
			}
		}
	}

	@Test
	void sessionOwnershipAlsoProtectsDirectSendingWithoutTheBatchModule() throws Exception {
		final State state = new State();
		final Session session = session(new Properties(), state);
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
			try (Mailer owner = builder(session, "direct-owner").buildMailer()) {
				owner.sync().sendMail(email());
				assertThatThrownBy(() -> builder(session, "other").buildMailer()).isInstanceOf(IllegalArgumentException.class);
				owner.sync().sendMail(email());
				assertThat(state.senders).containsExactly("direct-owner@example.test", "direct-owner@example.test");
			}
		}
	}

	@Test
	void libraryCreatedSessionsCannotBeClaimedByAnotherMailerEither() throws Exception {
		try (Mailer owner = mail.mailerBuilder().withSMTPServer("localhost", 25).withTransportModeLoggingOnly(true).buildMailer()) {
			final Properties before = (Properties) owner.getSession().getProperties().clone();
			assertThatThrownBy(() -> builder(owner.getSession(), "other").buildMailer()).isInstanceOf(IllegalArgumentException.class);
			assertThat(owner.getSession().getProperties()).isEqualTo(before);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void ownershipCallbacksCannotHandTheSamePropertiesToAnotherBuilder(final boolean sameSession) throws Exception {
		final OwnershipProperties properties = new OwnershipProperties();
		final State state = new State();
		final Session first = session(properties, state);
		final Session next = sameSession ? first : session(properties, state);
		final AtomicReference<Mailer> unexpected = new AtomicReference<>();
		final AtomicReference<Throwable> claiming = new AtomicReference<>();
		final AtomicReference<Throwable> retiring = new AtomicReference<>();
		properties.beforeClaim = () -> claiming.set(catchThrowable(() -> unexpected.set(builder(next, "nested").buildMailer())));
		try {
			try (Mailer owner = builder(first, "owner").buildMailer()) {
				assertThat(claiming.get()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs");
				properties.afterRelease = () -> retiring.set(catchThrowable(() -> unexpected.set(builder(next, "early").buildMailer())));
				assertThatThrownBy(() -> unexpected.set(builder(next, "late").buildMailer())).isInstanceOf(IllegalArgumentException.class);
				owner.sync().sendMail(email());
			}
			assertThat(retiring.get()).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs");
			try (Mailer replacement = builder(next, "replacement").buildMailer()) {
				replacement.sync().sendMail(email());
			}
			assertThat(state.headers).containsExactly("owner", "replacement");
		} finally {
			if (unexpected.get() != null) { unexpected.get().close(); }
		}
	}

	@Test
	void equalButIndependentPropertiesCanBeClaimedDuringAnotherBuild() throws Exception {
		final OwnershipProperties properties = new OwnershipProperties();
		final State state = new State();
		final Session first = session(properties, state);
		final Session second = session(new Properties(), state);
		assertThat(first.getProperties()).isEqualTo(second.getProperties());
		final AtomicReference<Mailer> concurrent = new AtomicReference<>();
		properties.beforeClaim = () -> concurrent.set(builder(second, "other").buildMailer());
		try (Mailer owner = builder(first, "owner").buildMailer()) {
			owner.sync().sendMail(email());
			concurrent.get().sync().sendMail(email());
			assertThat(state.headers).containsExactly("owner", "other");
		} finally {
			if (concurrent.get() != null) { concurrent.get().close(); }
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedMarkerWriteCanBeRetiredOnlyBySuccessfulCleanup(final boolean releaseFails) throws Exception {
		final OwnershipProperties properties = new OwnershipProperties();
		final Session session = session(properties, new State());
		final AssertionError publication = new AssertionError("after writing owner");
		final IllegalStateException cleanup = new IllegalStateException("after removing owner");
		properties.afterClaim = () -> { throw publication; };
		if (releaseFails) { properties.afterRelease = () -> { throw cleanup; }; }
		assertThatThrownBy(() -> builder(session, "failed").buildMailer()).isSameAs(publication);
		if (releaseFails) {
			assertThat(publication.getSuppressed()).containsExactly(cleanup);
			assertThatThrownBy(() -> {
				try (Mailer ignored = builder(session, "early").buildMailer()) { }
			}).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs");
		} else {
			assertThat(publication.getSuppressed()).isEmpty();
			try (Mailer replacement = builder(session, "replacement").buildMailer()) {
				replacement.sync().sendMail(email());
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedOwnerRemovalAndRecoveryBlockOnlyTheAffectedProperties(final boolean rollback) throws Exception {
		final OwnershipProperties properties = new OwnershipProperties();
		final State state = new State();
		final Session owner = session(properties, state);
		final Session alias = session(properties, state);
		failOwnerRelease(properties, owner, rollback);

		final Properties independent = new Properties();
		independent.putAll(properties);
		for (Session contender : List.of(alias, owner)) {
			assertStillOwned(contender);
		}
		try (Mailer replacement = builder(session(independent, state), "independent").buildMailer()) {
			replacement.sync().sendMail(email());
			assertThat(state.headers).containsExactly("independent");
		}
	}

	@ParameterizedTest
	@CsvSource({"false, false", "false, true", "true, false", "true, true"})
	void aSecondFailedReleaseCannotFreeAnEarlierOwner(final boolean firstRollback, final boolean secondRollback) throws Exception {
		final State state = new State();
		final var first = new OwnershipProperties();
		final var second = new OwnershipProperties();
		final Session firstOwner = session(first, state);
		final Session firstAlias = session(first, state);
		final Session secondOwner = session(second, state);
		final Session secondAlias = session(second, state);
		failOwnerRelease(first, firstOwner, firstRollback);
		assertStillOwned(firstAlias);

		failOwnerRelease(second, secondOwner, secondRollback);
		assertStillOwned(firstAlias);
		assertStillOwned(secondAlias);
		final Properties independent = new Properties();
		independent.putAll(first);
		final Session clean = session(independent, state);
		assertThat(clean.getProperties()).isEqualTo(first).isNotSameAs(first);
		try (Mailer ignored = builder(clean, "independent").buildMailer()) {
			assertStillOwned(firstOwner);
			assertStillOwned(secondOwner);
		}
		try (Mailer ignored = builder(clean, "reused").buildMailer()) {
			assertStillOwned(firstAlias);
			assertStillOwned(secondAlias);
		}
	}

	private void assertStillOwned(final Session contender) {
		final Properties before = new Properties();
		before.putAll(contender.getProperties());
		assertThatThrownBy(() -> {
			try (Mailer ignored = builder(contender, "early").withProperty("test.build", "early").buildMailer()) { }
		}).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs");
		assertThat(contender.getProperties()).isEqualTo(before);
	}

	private void failOwnerRelease(final OwnershipProperties properties, final Session owner, final boolean rollback) throws Exception {
		final IllegalStateException release = new IllegalStateException("after removing owner");
		final AssertionError recovery = new AssertionError("before restoring owner");
		properties.afterRelease = () -> { throw release; };
		properties.beforeRecovery = () -> { throw recovery; };

		if (rollback) {
			final IllegalStateException construction = new IllegalStateException("after applying property");
			properties.afterBuilderProperties = () -> { throw construction; };
			assertThatThrownBy(() -> builder(owner, "failed").withProperty("test.build", "attempt").buildMailer()).isSameAs(construction);
			assertThat(construction.getSuppressed()).containsExactly(release);
			assertThat(properties).doesNotContainKey("test.build");
			properties.afterBuilderProperties = () -> { };
		} else {
			final Mailer mailer = builder(owner, "first").withProperty("test.build", "original").buildMailer();
			assertThatThrownBy(mailer::close).isInstanceOf(ExecutionException.class).hasCause(release);
			assertThat(properties.getProperty("test.build")).isEqualTo("original");
		}
		assertThat(release.getSuppressed()).containsExactly(recovery);
		assertThat(properties).doesNotContainKey(MailerImpl.SESSION_OWNER);
	}

	@Test
	void constructionClaimsOwnershipBeforeConfiguringTheSession() throws Exception {
		final BuildProperties properties = new BuildProperties();
		final Session session = session(properties, new State());
		final CountDownLatch configuring = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		properties.afterBuilderProperties = () -> {
			configuring.countDown();
			await(finish);
		};
		final ExecutorService constructing = Executors.newSingleThreadExecutor();
		final Future<Mailer> first = constructing.submit(() -> builder(session, "owner-a").withProperty("test.build", "first").buildMailer());
		try {
			assertThat(configuring.await(5, SECONDS)).isTrue();
			assertThatThrownBy(() -> builder(session, "owner-b").buildMailer()).isInstanceOf(IllegalArgumentException.class);
		} finally {
			finish.countDown();
			try (Mailer owner = first.get(5, SECONDS)) {
				owner.sync().sendMail(email());
			}
			constructing.shutdownNow();
		}
	}

	@Test
	void failedFirstConstructionReleasesOnlyItsOwnOwnershipAndConverter() throws Exception {
		final BuildProperties properties = new BuildProperties();
		final State state = new State();
		final Session session = session(properties, state);
		final IllegalStateException failure = new IllegalStateException("test configuration failure");
		properties.afterBuilderProperties = () -> { throw failure; };
		assertThatThrownBy(() -> builder(session, "failed").withProperty("test.build", "fail").buildMailer()).isSameAs(failure);
		properties.afterBuilderProperties = () -> { };
		try (Mailer replacement = builder(session, "replacement").buildMailer()) {
			replacement.sync().sendMail(email());
			assertThat(state.senders).containsExactly("replacement@example.test");
		}
	}

	@Test
	void failedConstructionKeepsOwnershipUntilCallerSettingsAreRestored() throws Exception {
		final RollbackProperties properties = new RollbackProperties();
		final Object originalValue = new Object();
		properties.put("test.existing", originalValue);
		final State state = new State();
		final Session session = session(properties, state);
		final PrintStream originalDebugOutput = new PrintStream(new ByteArrayOutputStream());
		session.setDebugOut(originalDebugOutput);
		final Properties before = (Properties) properties.clone();
		final IllegalStateException failure = new IllegalStateException("late pool initialization failure");
		final CountDownLatch restoring = new CountDownLatch(1);
		final CountDownLatch finishRestore = new CountDownLatch(1);
		properties.beforeRestore = () -> { restoring.countDown(); await(finishRestore); };
		final ExecutorService constructing = Executors.newSingleThreadExecutor();
		final AtomicReference<Mailer> unexpectedReplacement = new AtomicReference<>();
		final Future<Throwable> failedBuild = constructing.submit(() -> {
			try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
				final BatchModule batch = mock(BatchModule.class);
				modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
				when(batch.prepareRegistration(any(), any(), any(), any(), any(), any())).thenReturn(() -> { throw failure; });
				when(batch.shutdownConnectionPools(session)).thenReturn(CompletableFuture.completedFuture(null));
				return catchThrowable(() -> mail.mailerBuilder(session)
						.withProperty("test.restore", "first-attempt").withProperty("test.existing", "changed")
						.withDebugConfig(SessionDebugConfig.builder().withEnabled(true)
								.withPrinter(new PrintStream(new ByteArrayOutputStream())).build()).buildMailer());
			}
		});
		try {
			assertThat(restoring.await(5, SECONDS)).isTrue();
			assertThat(session.getDebug()).isTrue();
			assertThatThrownBy(() -> unexpectedReplacement.set(builder(session, "replacement")
					.withProperty("test.restore", "replacement").buildMailer()))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs to another Mailer");
		} finally {
			finishRestore.countDown();
			try {
				assertThat(failedBuild.get(5, SECONDS)).isSameAs(failure);
			} finally {
				if (unexpectedReplacement.get() != null) { unexpectedReplacement.get().close(); }
				constructing.shutdownNow();
			}
		}
		assertThat(properties).isEqualTo(before);
		assertThat(properties.get("test.existing")).isSameAs(originalValue);
		assertThat(properties.containsKey("test.restore")).isFalse();
		assertThat(session.getDebug()).isFalse();
		assertThat(session.getDebugOut()).isSameAs(originalDebugOutput);
		try (Mailer replacement = builder(session, "replacement").withProperty("test.restore", "replacement").buildMailer()) {
			replacement.sync().sendMail(email());
			assertThat(properties.getProperty("test.restore")).isEqualTo("replacement");
			assertThat(state.senders).containsExactly("replacement@example.test");
		}
	}

	@Test
	void constructionClaimsSessionBeforeCapturingItsRestorationSnapshot() throws Exception {
		final RollbackProperties properties = new RollbackProperties();
		final Session session = session(properties, new State());
		properties.beforeSnapshot = () -> assertThat(properties.get("org.simplejavamail.internal.mailerOwner"))
				.as("Restoration state must be captured while this construction owns the Session").isNotNull();
		try (Mailer ignored = builder(session, "owner").withProperty("test.restore", "applied").buildMailer()) {
			assertThat(properties.getProperty("test.restore")).isEqualTo("applied");
		}
	}

	@Test
	void completedShutdownAllowsReusingTheSessionWithNewGovernance() throws Exception {
		final State state = new State();
		final Session session = session(new Properties(), state);
		try (Mailer first = builder(session, "owner-a").buildMailer()) {
			first.sync().sendMail(email());
		}
		try (Mailer replacement = builder(session, "owner-b").buildMailer()) {
			replacement.async().sendMail(email()).getCompletion().get(5, SECONDS);
			assertThat(state.senders).containsExactly("owner-a@example.test", "owner-b@example.test");
		}
	}

	@Test
	void aBoundPeerCannotReadTheSessionAfterItsReplacementTakesOver() throws Exception {
		final var probe = new RouteSelectionProbe();
		final var pool = peerPool();
		final var properties = new OwnershipProperties();
		final var state = new State();
		final var shared = session(properties, state);
		final var source = session(new Properties(), state);
		try (var peer = builder(shared, "peer").withConnectionPoolConfig(pool).buildMailer();
			 var fallback = builder(session(new Properties(), state), "fallback").buildMailer();
			 var sender = probe.build(() -> builder(source, "sender").withConnectionPoolConfig(pool)
					 .withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer())) {
			final var outcome = sender.async().sendMail(email()).getOutcome();
			try {
				final var bound = probe.bound();
				assertThat(bound.getConnectionObserver()).isSameAs(((MailerImpl) peer).connectionObserver());
				peer.closeAsync().get(5, SECONDS);
				try (var replacement = builder(shared, "replacement").withConnectionPoolConfig(pool).buildMailer()) {
					assertThat(bound.isCurrent()).isFalse();
					assertThat(replacement.getSession()).isSameAs(shared);
					properties.ownerRead.set(() -> { throw new IllegalStateException("old route read the replacement's Session"); });
					try {
						probe.release();
						final var failure = outcome.get(5, SECONDS).getFailure().orElseThrow();
						assertThat(failure).isInstanceOfSatisfying(MailException.class, rejected ->
								assertThat(rejected.getKind()).isEqualTo(MailFailureKind.CAPACITY));
						assertThat(properties.ownerRead.get()).isNotNull();
						assertThat(state.headers).isEmpty();
					} finally {
						properties.ownerRead.set(null);
					}
				}
			} finally {
				probe.release();
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	@SuppressWarnings("try")
	void closingPeerCannotLendItsSettingsWhileAnotherSendKeepsItRegistered(final boolean cachedSkip) throws Exception {
		final var probe = new RouteSelectionProbe();
		final var pool = peerPool();
		final var properties = new OwnershipProperties();
		final var state = new State();
		final var source = session(new Properties(), state);
		try (var peer = (MailerImpl) builder(session(properties, state), "peer").withConnectionPoolConfig(pool).buildMailer();
			 var fallback = builder(session(new Properties(), state), "fallback").buildMailer();
			 var sender = (MailerImpl) probe.build(() -> builder(source, "sender").withConnectionPoolConfig(pool)
					 .withSendHandlers(MailSendHandlers.builder().withResultObserver(ignored -> { }).build())
					 .withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build()).buildMailer());
			 var held = peer.operations().openScope()) {
			if (cachedSkip) {
				peer.connectionObserver().connectionStarting().failed(new ConnectException());
				sender.connectionObserver().connectionStarting().failed(new ConnectException());
			}
			probe.pauseAfterChecking(peer);
			final var outcome = sender.async().sendMail(email()).getOutcome();
			try {
				assertThat(probe.wasExcluded()).isEqualTo(cachedSkip);
				final var bound = probe.bound();
				assertThat(peer.closeAsync()).isNotDone();
				if (cachedSkip) {
					assertThat(bound).isNull();
					// The sender's own admitted work can still use its cached failure while draining.
					assertThat(sender.closeAsync()).isNotDone();
				} else {
					assertThat(bound.getConnectionObserver()).isSameAs(peer.connectionObserver());
					assertThat(bound.isCurrent()).isTrue();
				}
				properties.ownerRead.set(() -> { throw new IllegalStateException("closing peer admitted a new reader"); });
				probe.release();
				final var result = outcome.get(5, SECONDS);
				if (cachedSkip) {
					assertThat(result.getFailure()).isEmpty();
					// Only the admitted sender's skip and the actual fallback belong in the history.
					assertThat(result.getDiagnostics().orElseThrow().getConnectionHistory())
							.extracting(step -> step.isConnectionAttempted()).containsExactly(false, true);
					assertThat(state.headers).containsExactly("fallback");
				} else {
					assertThat(result.getSubmissionReceipt()).isEmpty();
					assertThat(result.getFailure().orElseThrow()).isInstanceOfSatisfying(MailException.class, rejected ->
							assertThat(rejected.getKind()).isEqualTo(MailFailureKind.CAPACITY));
					assertThat(state.headers).isEmpty();
				}
				assertThat(properties.ownerRead.get()).isNotNull();
			} finally {
				properties.ownerRead.set(null);
				probe.release();
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedOwnerLookupReleasesThePeerAndPreservesTheFailure(final boolean cachedSkip) throws Exception {
		final var pool = peerPool();
		final var properties = new OwnershipProperties();
		final var state = new State();
		final var failure = new IllegalStateException("owner lookup failed");
		try (var peer = (MailerImpl) builder(session(properties, state), "peer").withConnectionPoolConfig(pool).buildMailer();
			 var fallback = builder(session(new Properties(), state), "fallback").buildMailer();
			 var sender = (MailerImpl) builder(session(new Properties(), state), "sender").withConnectionPoolConfig(pool)
					 .withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build()).buildMailer()) {
			if (cachedSkip) {
				peer.connectionObserver().connectionStarting().failed(new ConnectException());
				sender.connectionObserver().connectionStarting().failed(new ConnectException());
			}
			properties.ownerRead.set(() -> { throw failure; });
			assertThatThrownBy(() -> sender.sync().sendMail(email())).isSameAs(failure);
			assertThat(peer.operations().isCurrentOperation()).isFalse();
			peer.closeAsync().get(5, SECONDS);
			assertThat(state.headers).isEmpty();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void peerShutdownDrainsAnAdmittedOwnerLookup(final boolean cachedSkip) throws Exception {
		final var pool = peerPool();
		final var properties = new OwnershipProperties();
		final var state = new State();
		try (var peer = (MailerImpl) builder(session(properties, state), "peer").withConnectionPoolConfig(pool).buildMailer();
			 var fallback = builder(session(new Properties(), state), "fallback").buildMailer()) {
			final var sender = builder(session(new Properties(), state), "sender").withConnectionPoolConfig(pool);
			if (cachedSkip) {
				sender.withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build());
			}
			try (var source = (MailerImpl) sender.buildMailer()) {
				if (cachedSkip) {
					peer.connectionObserver().connectionStarting().failed(new ConnectException());
					source.connectionObserver().connectionStarting().failed(new ConnectException());
				}
				properties.ownerRead.set(() -> {
					peer.closeAsync();
					assertThat(peer.operations().shutdown()).as("drain waits for the admitted reader").isNotDone();
					assertThat(peer.operations().isCurrentOperation()).isTrue();
					assertThatThrownBy(peer::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
				});
				source.sync().sendMail(email());
				assertThat(properties.ownerRead.get()).isNull();
				peer.closeAsync().get(5, SECONDS);
				assertThat(state.headers).containsExactly(cachedSkip ? "fallback" : "peer");
			}
		}
	}

	private static ConnectionPoolConfig peerPool() {
		return ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1)
				.withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build();
	}

	@Test
	void drainingShutdownKeepsOwnershipUntilAcceptedSendsFinish() throws Exception {
		final State state = new State();
		final CountDownLatch submitting = new CountDownLatch(1);
		final CountDownLatch finish = new CountDownLatch(1);
		final Session session = session(new Properties(), state);
		try (Mailer first = builder(session, "owner-a").buildMailer()) {
			// Initialize provider/MIME support before testing the shutdown interleaving, not cold-start duration.
			first.sync().sendMail(email());
			state.senders.clear();
			state.headers.clear();
			state.beforeSend = () -> { submitting.countDown(); await(finish); };
			final CompletableFuture<?> send = first.async().sendMail(email()).getCompletion();
			assertThat(submitting.await(5, SECONDS)).isTrue();
			final Future<Void> shutdown = first.closeAsync();
			try {
				assertThat(shutdown.isDone()).isFalse();
				assertThatThrownBy(() -> builder(session, "owner-b").buildMailer()).isInstanceOf(IllegalArgumentException.class);
			} finally {
				finish.countDown();
			}
			send.get(5, SECONDS);
			shutdown.get(5, SECONDS);
			state.beforeSend = () -> { };
			try (Mailer replacement = builder(session, "owner-b").buildMailer()) {
				first.close();
				replacement.sync().sendMail(email());
			}
			assertThat(state.senders).containsExactly("owner-a@example.test", "owner-b@example.test");
		} finally {
			finish.countDown();
		}
	}

	@Test
	void failedPoolRegistrationReleasesOwnershipAfterSuccessfulRollback() throws Exception {
		final Session session = session(new Properties(), new State());
		final IllegalStateException failure = new IllegalStateException("test pool registration failure");
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			final BatchModule batch = mock(BatchModule.class);
			modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
			when(batch.prepareRegistration(any(), any(), any(), any(), any(), any())).thenReturn(() -> { throw failure; });
			when(batch.shutdownConnectionPools(session)).thenReturn(CompletableFuture.completedFuture(null));
			assertThatThrownBy(() -> builder(session, "failed").buildMailer()).isSameAs(failure);
		}
		try (Mailer replacement = builder(session, "replacement").buildMailer()) {
			replacement.sync().sendMail(email());
		}
	}

	@Test
	void unresolvedPoolCleanupDoesNotAllowAnotherOwnerToTakeOver() throws Exception {
		final Session session = session(new Properties(), new State());
		final IllegalStateException failure = new IllegalStateException("test pool registration failure");
		final IllegalStateException cleanup = new IllegalStateException("test unresolved pool cleanup");
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			final BatchModule batch = mock(BatchModule.class);
			modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
			when(batch.prepareRegistration(any(), any(), any(), any(), any(), any())).thenReturn(() -> { throw failure; });
			when(batch.shutdownConnectionPools(session)).thenReturn(CompletableFuture.failedFuture(cleanup));
			assertThatThrownBy(() -> builder(session, "failed").buildMailer()).isSameAs(failure);
			assertThat(failure.getSuppressed()).hasSize(1);
			assertThat(failure.getSuppressed()[0]).hasCause(cleanup);
			assertThatThrownBy(() -> builder(session, "replacement").buildMailer()).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("already belongs to another Mailer");
		}
	}

	@Test
	void failedCallerStateRestorationDoesNotAllowAnotherOwnerToTakeOver() throws Exception {
		final RollbackProperties properties = new RollbackProperties();
		final Session session = session(properties, new State());
		final IllegalStateException failure = new IllegalStateException("test pool registration failure");
		final IllegalStateException restoration = new IllegalStateException("test caller state restoration failure");
		properties.beforeRestore = () -> { throw restoration; };
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			final BatchModule batch = mock(BatchModule.class);
			modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
			when(batch.prepareRegistration(any(), any(), any(), any(), any(), any())).thenReturn(() -> { throw failure; });
			when(batch.shutdownConnectionPools(session)).thenReturn(CompletableFuture.completedFuture(null));
			assertThatThrownBy(() -> builder(session, "failed").withProperty("test.restore", "applied").buildMailer()).isSameAs(failure);
			assertThat(failure.getSuppressed()).containsExactly(restoration);
			assertThatThrownBy(() -> builder(session, "replacement").buildMailer()).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("already belongs to another Mailer");
		}
	}

	private MailerFromSessionBuilderImpl builder(final Session session, final String owner) {
		return (MailerFromSessionBuilderImpl) SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(session)
				.withEmailOverrides(mail.emailBuilder().startingBlank().from(owner + "@example.test").withHeader("X-Owner", owner).buildEmail())
				.withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).withExpireAfter(Duration.ofMillis(0)).build())
				// This fixture verifies ownership, not wall-clock expiry.
				;
	}

	private Email email() {
		// Ownership tests must not wait for host DNS while Jakarta Mail generates a Message-ID.
		return mail.emailBuilder().startingBlank().fixingMessageId("<ownership-test@example.test>")
				.withRecipients(mail.recipientBuilder().withAddress("recipient@example.test").withType(RecipientType.TO).build())
				.withPlainText("ownership test").buildEmail();
	}

	private void send(final Mailer mailer, final boolean asynchronous) throws Exception {
		if (asynchronous) {
			mailer.async().sendMail(email()).getCompletion().get(5, SECONDS);
		} else {
			mailer.sync().sendMail(email());
		}
	}

	private static Session session(final Properties properties, final State state) throws Exception {
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "localhost");
		properties.setProperty("mail.smtp.port", "25");
		properties.put(State.class.getName(), state);
		final Session session = Session.getInstance(properties);
		session.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", RecordingTransport.class.getName(), "test", "1"));
		return session;
	}

	private static void await(final CountDownLatch latch) {
		try {
			assertThat(latch.await(10, SECONDS)).isTrue();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new AssertionError(interrupted);
		}
	}

	private static final class OwnershipProperties extends BuildProperties {
		private final AtomicReference<Runnable> ownerRead = new AtomicReference<>();
		private Runnable beforeClaim = () -> { };
		private Runnable afterClaim = () -> { };
		private Runnable afterRelease = () -> { };
		private Runnable beforeRecovery = () -> { };

		@Override
		public Object get(final Object key) {
			if (MailerImpl.SESSION_OWNER.equals(key)) {
				final Runnable action = ownerRead.getAndSet(null);
				if (action != null) { action.run(); }
			}
			return super.get(key);
		}

		@Override
		public synchronized Object putIfAbsent(final Object key, final Object value) {
			if (MailerImpl.SESSION_OWNER.equals(key)) { beforeRecovery.run(); }
			return super.putIfAbsent(key, value);
		}

		@Override
		public synchronized Object put(final Object key, final Object value) {
			if (!MailerImpl.SESSION_OWNER.equals(key)) { return super.put(key, value); }
			final Runnable before = beforeClaim;
			final Runnable after = afterClaim;
			beforeClaim = afterClaim = () -> { };
			before.run();
			final Object previous = super.put(key, value);
			after.run();
			return previous;
		}

		@Override
		public synchronized Object remove(final Object key) {
			final Object previous = super.remove(key);
			if (MailerImpl.SESSION_OWNER.equals(key)) {
				final Runnable after = afterRelease;
				afterRelease = () -> { };
				after.run();
			}
			return previous;
		}
	}

	private static class BuildProperties extends Properties {
		Runnable afterBuilderProperties = () -> { };

		@Override
		public Object put(final Object key, final Object value) {
			final Object previous = super.put(key, value);
			// Pause after an actual builder property is applied, outside the Properties monitor.
			if ("test.build".equals(key)) {
				afterBuilderProperties.run();
			}
			return previous;
		}
	}

	private static final class State {
		private final List<String> senders = new CopyOnWriteArrayList<>();
		private final List<String> headers = new CopyOnWriteArrayList<>();
		private Runnable beforeSend = () -> { };
	}

	private static final class RollbackProperties extends Properties {
		private Runnable beforeSnapshot = () -> { };
		private Runnable beforeRestore = () -> { };

		@Override
		public boolean containsKey(final Object key) {
			if ("test.restore".equals(key)) { beforeSnapshot.run(); }
			return super.containsKey(key);
		}

		@Override
		public Object remove(final Object key) {
			if ("test.restore".equals(key)) { beforeRestore.run(); }
			return super.remove(key);
		}
	}

	public static final class RecordingTransport extends Transport {
		private final State state;

		public RecordingTransport(final Session session, final URLName name) {
			super(session, name);
			state = (State) session.getProperties().get(State.class.getName());
		}

		@Override
		protected boolean protocolConnect(final String host, final int port, final String user, final String password) {
			return true;
		}

		@Override
		public void sendMessage(final Message message, final Address[] recipients) throws MessagingException {
			state.beforeSend.run();
			state.senders.add(message.getFrom()[0].toString());
			state.headers.add(message.getHeader("X-Owner")[0]);
		}
	}
}
