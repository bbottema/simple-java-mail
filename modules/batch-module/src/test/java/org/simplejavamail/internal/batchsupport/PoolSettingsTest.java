package org.simplejavamail.internal.batchsupport;

import java.time.Duration;
import org.bbottema.genericobjectpool.ExpirationPolicy;
import org.bbottema.genericobjectpool.PoolableObject;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.batch.BatchTransportPoolConfiguration;
import org.simplejavamail.smtpconnectionpool.SessionTransport;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PoolSettingsTest {
	@Test
	void validatesTheEffectivePairAfterClusterInheritance() {
		final UUID cluster = UUID.randomUUID();
		final OperationalConfig configuration = mock(OperationalConfig.class);
		when(configuration.getConnectionPoolCoreSize()).thenReturn(2);
		when(configuration.getConnectionPoolMaxSize()).thenReturn(1);
		when(configuration.getConnectionPoolClaimTimeout()).thenReturn(Duration.ZERO);
		when(configuration.getConnectionPoolExpireAfter()).thenReturn(Duration.ZERO);
		when(configuration.getConnectionPoolExpireAfterCreation()).thenReturn(null);
		when(configuration.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
		when(configuration.getConnectionPoolClusterConfigs()).thenReturn(Map.of(cluster, ConnectionPoolClusterConfig.builder().coreSize(0).build()));
		assertThat(PoolSettings.from(configuration, cluster).<String>toSmtpClusterConfig().getConfigBuilder().build().getDefaultCorePoolSize()).isZero();
		assertThatThrownBy(() -> PoolSettings.from(configuration, UUID.randomUUID())).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("coreSize").hasMessageContaining("maxSize");
		when(configuration.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofMillis(-1));
		assertThatThrownBy(() -> PoolSettings.from(configuration, cluster)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("claimTimeoutMillis");
	}

	@Test
	void selectsTheConfiguredExpirationPolicies() {
		assertThat(policy(0, null).hasExpired(poolable(100, 100))).isFalse();

		ExpirationPolicy<SessionTransport> idleOnly = policy(50, null);
		assertThat(idleOnly.hasExpired(poolable(0, 49))).isFalse();
		assertThat(idleOnly.hasExpired(poolable(0, 50))).isTrue();

		ExpirationPolicy<SessionTransport> creationOnly = policy(0, 50);
		assertThat(creationOnly.hasExpired(poolable(49, 0))).isFalse();
		assertThat(creationOnly.hasExpired(poolable(50, 0))).isTrue();

		ExpirationPolicy<SessionTransport> combined = policy(50, 50);
		assertThat(combined.hasExpired(poolable(49, 49))).isFalse();
		assertThat(combined.hasExpired(poolable(50, 0))).isTrue();
		assertThat(combined.hasExpired(poolable(0, 50))).isTrue();
	}

	@Test
	void idleExpiryDoesNotCountTimeWhileTheConnectionIsBorrowed() {
		assertThat(policy(50, null).hasExpired(poolable(1000, 1000, 0))).isFalse();
	}

	@Test
	void theWholeIdleIntervalBeginsAfterHealthyReturn() {
		final ExpirationPolicy<SessionTransport> idleOnly = policy(50, null);
		final PoolableObject<SessionTransport> returned = poolable(1000, 1000, 0);
		assertThat(idleOnly.hasExpired(returned)).isFalse();
		when(returned.idleAgeMs()).thenReturn(49L);
		assertThat(idleOnly.hasExpired(returned)).isFalse();
		when(returned.idleAgeMs()).thenReturn(50L);
		assertThat(idleOnly.hasExpired(returned)).isTrue();
	}

	@Test
	void borrowingAndReturningAgainStartsANewIdleInterval() {
		final ExpirationPolicy<SessionTransport> idleOnly = policy(50, null);
		final PoolableObject<SessionTransport> reused = poolable(1000, 1000, 49);
		assertThat(idleOnly.hasExpired(reused)).isFalse();
		// The upstream idle-age contract reports zero while borrowed and immediately after healthy return.
		when(reused.idleAgeMs()).thenReturn(0L);
		assertThat(idleOnly.hasExpired(reused)).isFalse();
		when(reused.idleAgeMs()).thenReturn(49L);
		assertThat(idleOnly.hasExpired(reused)).isFalse();
		when(reused.idleAgeMs()).thenReturn(50L);
		assertThat(idleOnly.hasExpired(reused)).isTrue();
	}

	@Test
	void creationAgeRemainsIndependentAndZeroDisablesOnlyIdleExpiry() {
		final PoolableObject<SessionTransport> oldReturnedConnection = poolable(1000, 20, 0);
		assertThat(policy(50, 1000).hasExpired(oldReturnedConnection)).isTrue();
		assertThat(policy(0, 1000).hasExpired(oldReturnedConnection)).isTrue();
		assertThat(policy(0, null).hasExpired(poolable(1000, 1000, 1000))).isFalse();
		assertThat(policy(0, 1001).hasExpired(poolable(1000, 1000, 1000))).isFalse();
	}

	@Test
	void clusterCanInheritOrOverrideGlobalCreationAgeExpiration() {
		UUID inherited = UUID.randomUUID();
		UUID overridden = UUID.randomUUID();
		Map<UUID, ConnectionPoolClusterConfig> clusters = new LinkedHashMap<>();
		clusters.put(inherited, ConnectionPoolClusterConfig.builder().build());
		clusters.put(overridden, ConnectionPoolClusterConfig.builder().expireAfterCreation(Duration.ofMillis(75)).build());

		OperationalConfig operationalConfig = mock(OperationalConfig.class);
		when(operationalConfig.getConnectionPoolCoreSize()).thenReturn(0);
		when(operationalConfig.getConnectionPoolMaxSize()).thenReturn(1);
		when(operationalConfig.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofMillis(100));
		when(operationalConfig.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMillis(0));
		when(operationalConfig.getConnectionPoolExpireAfterCreation()).thenReturn(Duration.ofMillis(50));
		when(operationalConfig.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
		when(operationalConfig.getConnectionPoolClusterConfigs()).thenReturn(clusters);

		assertThat(policy(operationalConfig, inherited).hasExpired(poolable(50, 0))).isTrue();
		assertThat(policy(operationalConfig, overridden).hasExpired(poolable(50, 0))).isFalse();
		assertThat(policy(operationalConfig, overridden).hasExpired(poolable(75, 0))).isTrue();
	}

	private static ExpirationPolicy<SessionTransport> policy(final int expireAfterMillis,
			final Integer expireAfterCreationMillis) {
		BatchTransportPoolConfiguration.Builder builder = BatchTransportPoolConfiguration.builder()
				.withExpireAfter(Duration.ofMillis(expireAfterMillis));
		if (expireAfterCreationMillis != null) {
			builder.withExpireAfterCreation(Duration.ofMillis(expireAfterCreationMillis));
		}
		BatchTransportPoolConfiguration configuration = builder.build();
		return PoolSettings.from(configuration).<String>toSmtpClusterConfig()
				.getConfigBuilder().build().getDefaultExpirationPolicy();
	}

	private static ExpirationPolicy<SessionTransport> policy(final OperationalConfig operationalConfig,
			final UUID clusterKey) {
		return PoolSettings.from(operationalConfig, clusterKey).<UUID>toSmtpClusterConfig()
				.getConfigBuilder().build().getDefaultExpirationPolicy();
	}

	private static PoolableObject<SessionTransport> poolable(final long ageMillis, final long idleAgeMillis) {
		return poolable(ageMillis, 0, idleAgeMillis);
	}

	@SuppressWarnings("unchecked")
	private static PoolableObject<SessionTransport> poolable(final long ageMillis, final long allocationAgeMillis,
			final long idleAgeMillis) {
		PoolableObject<SessionTransport> poolableObject = mock(PoolableObject.class);
		when(poolableObject.getExpiriesMs()).thenReturn(new HashMap<>());
		when(poolableObject.ageMs()).thenReturn(ageMillis);
		when(poolableObject.allocationAgeMs()).thenReturn(allocationAgeMillis);
		when(poolableObject.idleAgeMs()).thenReturn(idleAgeMillis);
		return poolableObject;
	}
}
