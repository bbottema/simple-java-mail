package org.simplejavamail.internal.batchsupport;

import java.time.Duration;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.bbottema.clusteredobjectpool.core.ClusterConfig;
import org.junit.jupiter.api.Test;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.LogEvent;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.smtpconnectionpool.SessionTransport;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionPool;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionPoolClustered;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY;
import static java.util.concurrent.TimeUnit.SECONDS;

class BatchSupportTest {

	@Test
	void preparationRejectsBothProviderPoolSelectorsBeforePublishingAnyResource() {
		final BatchSupport batch = new BatchSupport();
		final OperationalConfig config = operationalConfig(0, 1, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN);
		for (String key : java.util.List.of("mail.transport.protocol", "mail.transport.protocol.rfc822")) {
			final Session selected = session();
			selected.getProperties().setProperty(key, "smtppool");
			assertThatThrownBy(() -> batch.prepareRegistration(config, UUID.randomUUID(), selected,
					mock(SendingAllowance.class), PoolConnectionObserver.NONE, null))
					.isInstanceOf(BatchTransportException.class).hasMessageContaining("smtppool");
			assertThat(batch).extracting("batchTransportEngine", "smtpConnectionPool").containsOnlyNulls();
		}
	}

	@Test
	void activationUsesCapturedPoolSettingsAndLeavesTheTokenSupplierLazy() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final OperationalConfig config = operationalConfig(0, 1, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN);
		final Session owner = session();
		final UUID cluster = UUID.randomUUID();
		final AtomicInteger calls = new AtomicInteger();
		final var registration = batch.prepareRegistration(config, cluster, owner, mock(SendingAllowance.class),
				PoolConnectionObserver.NONE, () -> "token-" + calls.incrementAndGet());
		assertThat(batch).extracting("batchTransportEngine", "smtpConnectionPool").containsOnlyNulls();
		when(config.getConnectionPoolCoreSize()).thenThrow(new AssertionError("Re-read the original configuration"));
		try {
			registration.activate();
			assertThat(batch.poolMembers(cluster)).containsOnlyKeys(owner);
			assertThat(calls).hasValue(0);
		} finally {
			batch.shutdownConnectionPools(owner).get(5, SECONDS);
		}
	}

	@Test
	void retiringBetweenSelectionAndBindingIsACapacityFailure() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final Session session = session();
		final UUID cluster = UUID.randomUUID();
		final var selected = mock(org.simplejavamail.smtpconnectionpool.SmtpTransportSelection.class);
		when(selected.getSession()).thenReturn(session);
		when(selected.isCurrent()).thenReturn(false);
		final var engine = mock(BatchTransportEngine.class);
		when(engine.select(cluster, session, null, null)).thenReturn(selected);
		final Field field = BatchSupport.class.getDeclaredField("batchTransportEngine");
		field.setAccessible(true);
		field.set(batch, engine);
		assertThatThrownBy(() -> batch.selectTransport(cluster, session, true, null))
				.isInstanceOfSatisfying(BatchTransportException.class, failure -> {
					assertThat(failure.getKind()).isEqualTo(org.simplejavamail.api.mailer.MailFailureKind.CAPACITY);
					assertThat(failure.getSubmissionReceipt()).isEmpty();
				});
	}

	@Test
	void startupLoggingCannotReplaceAnEngineThatHasAlreadyAcceptedAnotherMember() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final Session owner = session();
		final Session nested = session();
		final UUID cluster = UUID.randomUUID();
		final var configuration = operationalConfig(0, 1, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN);
		final var nestedPool = new java.util.concurrent.atomic.AtomicReference<SmtpConnectionPoolClustered<UUID>>();
		final Logger logger = (Logger) LogManager.getLogger(BatchSupport.class);
		final var observer = new AbstractAppender("nested-registration", null, null, false, Property.EMPTY_ARRAY) {
			private boolean called;
			@Override public void append(final LogEvent event) {
				if (called) { return; }
				called = true;
				batch.registerToCluster(configuration, cluster, nested, mock(SendingAllowance.class));
				try { nestedPool.set(smtpConnectionPool(batch)); }
				catch (Exception failure) { throw new AssertionError(failure); }
			}
		};
		observer.start();
		logger.addAppender(observer);
		try {
			batch.registerToCluster(configuration, cluster, owner, mock(SendingAllowance.class));
			assertThat(nestedPool.get()).isSameAs(smtpConnectionPool(batch));
			assertThat(batch.poolMembers(cluster)).containsOnlyKeys(owner, nested);
		} finally {
			logger.removeAppender(observer);
			observer.stop();
			batch.shutdownConnectionPools(owner).get(5, SECONDS);
			batch.shutdownConnectionPools(nested).get(5, SECONDS);
			if (nestedPool.get() != null && nestedPool.get() != smtpConnectionPool(batch)) {
				nestedPool.get().shutDown().get(5, SECONDS);
			}
		}
	}

	@Test
	void shutdownBeforeAnyRegistrationCompletesWithoutCreatingPoolResources() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final Future<Void> shutdown = batch.shutdownConnectionPools(session());
		assertThat(shutdown).isDone();
		assertThat(shutdown.get(5, SECONDS)).isNull();
		assertThat(batch).extracting("batchTransportEngine", "smtpConnectionPool").containsOnlyNulls();
	}

	@Test
	void invalidEffectiveSettingsFailBeforeCreatingPoolResources() {
		final BatchSupport batch = new BatchSupport();
		final OperationalConfig invalid = operationalConfig(2, 1, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN);
		assertThatThrownBy(() -> batch.registerToCluster(invalid, UUID.randomUUID(), session(), mock(SendingAllowance.class)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("coreSize").hasMessageContaining("maxSize");
		assertThat(batch).extracting("batchTransportEngine", "smtpConnectionPool").containsOnlyNulls();
	}

	@Test
	void shortLivedClustersLeaveNoSettingsBehindWhileOtherMailersRemainRegistered() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID longLivedCluster = UUID.randomUUID();
		final Session longLivedSession = session();
		final OperationalConfig configuration = operationalConfig(0, 2, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN);
		batch.registerToCluster(configuration, longLivedCluster, longLivedSession, mock(SendingAllowance.class));
		try {
			for (int index = 0; index < 3; index++) {
				final UUID transientCluster = UUID.randomUUID();
				final Session transientSession = session();
				batch.registerToCluster(configuration, transientCluster, transientSession, mock(SendingAllowance.class));
				batch.shutdownConnectionPools(transientSession).get();
				assertThat(smtpConnectionPool(batch).isClusterRegistered(transientCluster)).isFalse();
				assertThat(clusterSettings(batch)).containsOnlyKeys(longLivedCluster);
			}
		} finally {
			batch.shutdownConnectionPools(longLivedSession).get();
		}
		assertThat(clusterSettings(batch)).isEmpty();
		assertThat(smtpConnectionPool(batch).isClusterRegistered(longLivedCluster)).isFalse();
	}

	@Test
	void clusterSettingsRemainUntilTheLastParticipantClosesAndLaterRegistrationStartsFresh() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session first = session();
		final Session second = session();
		try {
			try {
				batch.registerToCluster(operationalConfig(0, 2, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN), cluster, first, mock(SendingAllowance.class));
				batch.registerToCluster(operationalConfig(0, 7, 200, 6000, LoadBalancingStrategy.RANDOM_ACCESS), cluster, second, mock(SendingAllowance.class));
				assertPoolConfig(smtpConnectionPool(batch).getClusterConfig(cluster), 0, 2, 100, "RoundRobinLoadBalancing");
			} finally {
				batch.shutdownConnectionPools(first).get();
			}
			assertPoolConfig(smtpConnectionPool(batch).getClusterConfig(cluster), 0, 2, 100, "RoundRobinLoadBalancing");
		} finally {
			batch.shutdownConnectionPools(second).get();
		}
		assertThat(clusterSettings(batch)).isEmpty();
		batch.registerToCluster(operationalConfig(0, 7, 200, 6000, LoadBalancingStrategy.RANDOM_ACCESS), cluster, second, mock(SendingAllowance.class));
		try {
			assertPoolConfig(smtpConnectionPool(batch).getClusterConfig(cluster), 0, 7, 200, "RandomAccessLoadBalancing");
		} finally {
			batch.shutdownConnectionPools(second).get();
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<UUID, ?> clusterSettings(final BatchSupport batch) throws Exception {
		final Field engineField = BatchSupport.class.getDeclaredField("batchTransportEngine");
		engineField.setAccessible(true);
		final Field settingsField = BatchTransportEngine.class.getDeclaredField("clusterSettings");
		settingsField.setAccessible(true);
		return (Map<UUID, ?>) settingsField.get(engineField.get(batch));
	}

	@Test
	void completedRetirementDoesNotForgetAParticipantRegisteredDuringDisposal() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session retiring = mock(Session.class);
		final Transport transport = mock(Transport.class);
		when(retiring.getProperties()).thenReturn(new Properties());
		when(retiring.getTransport()).thenReturn(transport);
		when(transport.isConnected()).thenReturn(true);
		final CountDownLatch disposing = new CountDownLatch(1);
		final CountDownLatch finishDisposal = new CountDownLatch(1);
		doAnswer(invocation -> {
			disposing.countDown();
			assertThat(finishDisposal.await(5, SECONDS)).isTrue();
			return null;
		}).when(transport).close();
		final Session replacement = session();
		batch.registerToCluster(operationalConfig(0, 2, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN), cluster, retiring, mock(SendingAllowance.class));
		batch.acquireTransport(cluster, retiring, true, null).signalTransportUsed();
		final Future<Void> shutdown = batch.shutdownConnectionPools(retiring);
		try {
			assertThat(disposing.await(5, SECONDS)).isTrue();
			assertThat(shutdown.isDone()).isFalse();
			batch.registerToCluster(operationalConfig(0, 7, 200, 6000, LoadBalancingStrategy.RANDOM_ACCESS), cluster, replacement, mock(SendingAllowance.class));
			finishDisposal.countDown();
			shutdown.get(5, SECONDS);
			assertThat(clusterSettings(batch)).containsOnlyKeys(cluster);
			assertPoolConfig(smtpConnectionPool(batch).getClusterConfig(cluster), 0, 2, 100, "RoundRobinLoadBalancing");
		} finally {
			finishDisposal.countDown();
			shutdown.get(5, SECONDS);
			batch.shutdownConnectionPools(replacement).get(5, SECONDS);
		}
		assertThat(clusterSettings(batch)).isEmpty();
	}

	@Test
	void registerToClusterDoesNotInstantiateAProbeTransportForTheMailerAdapter() throws Exception {
		BatchSupport batchSupport = new BatchSupport();
		UUID cluster = UUID.randomUUID();
		Session session = mock(Session.class);
		when(session.getProperties()).thenReturn(new Properties());

		try {
			batchSupport.registerToCluster(operationalConfig(0, 1, 1000, 5000, LoadBalancingStrategy.ROUND_ROBIN), cluster, session, mock(SendingAllowance.class));

			verify(session, never()).getTransport();
		} finally {
			batchSupport.shutdownConnectionPools(session).get();
		}
		assertThatThrownBy(() -> batchSupport.acquireTransport(cluster, session, true, null))
				.isInstanceOf(BatchTransportException.class)
				.hasMessageContaining("No Sessions are registered");
	}

	@Test
	void acquireTransportRetainsItsOAuth2TokenProviderWithoutCopyingAnAlias() throws Exception {
		BatchSupport batchSupport = new BatchSupport();
		UUID cluster = UUID.randomUUID();
		Session session = mock(Session.class);
		Transport transport = mock(Transport.class);
		Properties properties = new Properties();
		properties.setProperty("mail.smtp.user", "user@example.com");
		AtomicInteger calls = new AtomicInteger();
		Supplier<String> provider = () -> "token-" + calls.incrementAndGet();
		properties.put(OAUTH2_TOKEN_PROVIDER_PROPERTY, provider);
		when(session.getProperties()).thenReturn(properties);
		when(session.getTransport()).thenReturn(transport);

		try {
			batchSupport.registerToCluster(operationalConfig(0, 1, 1000, 5000, LoadBalancingStrategy.ROUND_ROBIN), cluster, session, mock(SendingAllowance.class));
			LifecycleDelegatingTransport pooledTransport = batchSupport.acquireTransport(cluster, session, true, null);

			assertThat(properties.get(OAUTH2_TOKEN_PROVIDER_PROPERTY)).isSameAs(provider);
			assertThat(properties).doesNotContainKey(SmtpConnectionPool.OAUTH2_TOKEN_PROVIDER_PROPERTY);
			assertThat(calls).hasValue(1);
			verify(transport).connect(null, "token-1");
			pooledTransport.signalTransportUsed();
		} finally {
			batchSupport.shutdownConnectionPools(session).get();
		}
	}

	@Test
	void explicitOrdinaryAuthenticationDoesNotReadCanonicalOrLegacyTokenProperties() throws Exception {
		final BatchSupport batch = new BatchSupport();
		final UUID cluster = UUID.randomUUID();
		final Session session = mock(Session.class);
		final Transport transport = mock(Transport.class);
		final Properties properties = new Properties();
		final AtomicInteger calls = new AtomicInteger();
		final Supplier<String> stale = () -> { calls.incrementAndGet(); throw new IllegalStateException("Retired callback"); };
		properties.put(OAUTH2_TOKEN_PROVIDER_PROPERTY, stale);
		properties.put(SmtpConnectionPool.OAUTH2_TOKEN_PROVIDER_PROPERTY, stale);
		properties.setProperty(SmtpConnectionPool.OAUTH2_TOKEN_PROPERTY, "unused-legacy-token");
		when(session.getProperties()).thenReturn(properties);
		when(session.getTransport()).thenReturn(transport);
		final Map<Object, Object> original = new HashMap<>(properties);
		try {
			batch.registerToCluster(operationalConfig(0, 1, 1000, 5000, LoadBalancingStrategy.ROUND_ROBIN),
					cluster, session, mock(SendingAllowance.class), PoolConnectionObserver.NONE, null);
			final LifecycleDelegatingTransport borrowed = batch.acquireTransport(cluster, session, true, null);
			verify(transport).connect();
			borrowed.signalTransportUsed();
			assertThat(calls).hasValue(0);
			assertThat(properties).containsAllEntriesOf(original);
		} finally {
			batch.shutdownConnectionPools(session).get();
		}
	}

	@Test
	void registerToClusterUsesSeparatePoolConfigPerClusterKey() throws Exception {
		BatchSupport batchSupport = new BatchSupport();
		UUID clusterA = UUID.randomUUID();
		UUID clusterB = UUID.randomUUID();
		Session sessionA = session();
		Session sessionB = session();

		try {
			batchSupport.registerToCluster(operationalConfig(0, 2, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN), clusterA, sessionA, mock(SendingAllowance.class));
			batchSupport.registerToCluster(operationalConfig(0, 7, 200, 6000, LoadBalancingStrategy.RANDOM_ACCESS), clusterB, sessionB, mock(SendingAllowance.class));

			SmtpConnectionPoolClustered<UUID> smtpConnectionPool = smtpConnectionPool(batchSupport);
			assertPoolConfig(smtpConnectionPool.getClusterConfig(clusterA), 0, 2, 100, "RoundRobinLoadBalancing");
			assertPoolConfig(smtpConnectionPool.getClusterConfig(clusterB), 0, 7, 200, "RandomAccessLoadBalancing");
		} finally {
			batchSupport.shutdownConnectionPools(sessionA).get();
			batchSupport.shutdownConnectionPools(sessionB).get();
		}
	}

	@Test
	void registerToClusterUsesPropertyConfiguredOverridesForMatchingClusterKey() throws Exception {
		BatchSupport batchSupport = new BatchSupport();
		UUID configuredCluster = UUID.randomUUID();
		UUID fallbackCluster = UUID.randomUUID();
		Session configuredSession = session();
		Session fallbackSession = session();
		Map<UUID, ConnectionPoolClusterConfig> configuredClusters = new HashMap<>();
		configuredClusters.put(configuredCluster, ConnectionPoolClusterConfig.builder()
				.coreSize(0)
				.maxSize(9)
				.claimTimeout(Duration.ofMillis(300))
				.expireAfter(Duration.ofMillis(7000))
				.loadBalancingStrategy(LoadBalancingStrategy.RANDOM_ACCESS)
				.build());

		try {
			OperationalConfig operationalConfig = operationalConfig(1, 2, 100, 5000, LoadBalancingStrategy.ROUND_ROBIN, configuredClusters);
			batchSupport.registerToCluster(operationalConfig, configuredCluster, configuredSession, mock(SendingAllowance.class));
			batchSupport.registerToCluster(operationalConfig, fallbackCluster, fallbackSession, mock(SendingAllowance.class));

			SmtpConnectionPoolClustered<UUID> smtpConnectionPool = smtpConnectionPool(batchSupport);
			assertPoolConfig(smtpConnectionPool.getClusterConfig(configuredCluster), 0, 9, 300, "RandomAccessLoadBalancing");
			assertPoolConfig(smtpConnectionPool.getClusterConfig(fallbackCluster), 1, 2, 100, "RoundRobinLoadBalancing");
		} finally {
			batchSupport.shutdownConnectionPools(configuredSession).get();
			batchSupport.shutdownConnectionPools(fallbackSession).get();
		}
	}

	private static OperationalConfig operationalConfig(int corePoolSize, int maxPoolSize, int claimTimeoutMillis, int expireAfterMillis,
													  LoadBalancingStrategy loadBalancingStrategy) {
		return operationalConfig(corePoolSize, maxPoolSize, claimTimeoutMillis, expireAfterMillis, loadBalancingStrategy, Collections.emptyMap());
	}

	private static OperationalConfig operationalConfig(int corePoolSize, int maxPoolSize, int claimTimeoutMillis, int expireAfterMillis,
													  LoadBalancingStrategy loadBalancingStrategy,
													  Map<UUID, ConnectionPoolClusterConfig> connectionPoolClusterConfigs) {
		OperationalConfig operationalConfig = mock(OperationalConfig.class);
		when(operationalConfig.getConnectionPoolCoreSize()).thenReturn(corePoolSize);
		when(operationalConfig.getConnectionPoolMaxSize()).thenReturn(maxPoolSize);
		when(operationalConfig.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofMillis(claimTimeoutMillis));
		when(operationalConfig.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMillis(expireAfterMillis));
		when(operationalConfig.getConnectionPoolExpireAfterCreation()).thenReturn(null);
		when(operationalConfig.getConnectionPoolLoadBalancingStrategy()).thenReturn(loadBalancingStrategy);
		when(operationalConfig.getConnectionPoolClusterConfigs()).thenReturn(connectionPoolClusterConfigs);
		return operationalConfig;
	}

	private static Session session() {
		return Session.getInstance(new Properties());
	}

	private static void assertPoolConfig(ClusterConfig<UUID, Session, SessionTransport> clusterConfig, int corePoolSize, int maxPoolSize,
										 long claimTimeoutMillis, String loadBalancingStrategyClassName) {
		assertThat(clusterConfig.getDefaultCorePoolSize()).isEqualTo(corePoolSize);
		assertThat(clusterConfig.getDefaultMaxPoolSize()).isEqualTo(maxPoolSize);
		assertThat(clusterConfig.getClaimTimeout().getDurationMs()).isEqualTo(claimTimeoutMillis);
		assertThat(clusterConfig.getLoadBalancingStrategy().getClass().getSimpleName()).isEqualTo(loadBalancingStrategyClassName);
	}

	@SuppressWarnings("unchecked")
	private static SmtpConnectionPoolClustered<UUID> smtpConnectionPool(BatchSupport batchSupport) throws Exception {
		Field field = BatchSupport.class.getDeclaredField("smtpConnectionPool");
		field.setAccessible(true);
		return (SmtpConnectionPoolClustered<UUID>) field.get(batchSupport);
	}
}
