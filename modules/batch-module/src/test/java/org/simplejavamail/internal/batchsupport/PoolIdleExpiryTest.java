package org.simplejavamail.internal.batchsupport;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.junit.jupiter.api.Test;
import org.simplejavamail.batch.BatchTransportPoolConfiguration;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionPoolClustered;
import org.simplejavamail.smtpconnectionpool.SmtpTransportLease;

import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises the configured policy at the real pool's healthy lease-return boundary. */
class PoolIdleExpiryTest {

	@Test
	void aLongLeaseGetsTheWholeIdleIntervalAfterReturn() throws Exception {
		try (PoolFixture fixture = new PoolFixture(1000, null)) {
			final SmtpTransportLease lease = fixture.claim();
			final IdleExpiryTransport transport = (IdleExpiryTransport) lease.getTransport();
			final CompletableFuture<Void> disposed = lease.getDisposalCompletion().toCompletableFuture();
			long returnStarted;
			try {
				assertThatThrownBy(() -> disposed.get(1200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			} finally {
				returnStarted = System.nanoTime();
				assertThat(lease.release()).isTrue();
			}
			assertThatThrownBy(() -> disposed.get(750, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			disposed.get(3, TimeUnit.SECONDS);
			assertFullIdleInterval(transport, returnStarted);
		}
	}

	@Test
	void reusingTheSameConnectionRestartsItsIdleInterval() throws Exception {
		try (PoolFixture fixture = new PoolFixture(1000, null)) {
			final SmtpTransportLease first = fixture.claim();
			final IdleExpiryTransport transport = (IdleExpiryTransport) first.getTransport();
			final CompletableFuture<Void> disposed = first.getDisposalCompletion().toCompletableFuture();
			assertThat(first.release()).isTrue();
			assertThatThrownBy(() -> disposed.get(400, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			final SmtpTransportLease second = fixture.claim();
			long returnStarted;
			try {
				assertThat(second.getTransport()).isSameAs(transport);
				assertThatThrownBy(() -> disposed.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			} finally {
				returnStarted = System.nanoTime();
				assertThat(second.release()).isTrue();
			}
			assertThatThrownBy(() -> disposed.get(750, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			disposed.get(3, TimeUnit.SECONDS);
			assertFullIdleInterval(transport, returnStarted);
		}
	}

	private static void assertFullIdleInterval(final IdleExpiryTransport transport, final long returnStarted) {
		// Upstream timestamps have millisecond precision; elapsed time here uses the monotonic clock.
		assertThat(transport.closedAtNanos - returnStarted).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(999));
	}

	@Test
	void creationAgeStillRetiresAnOldConnectionAfterAnActiveLeaseReturns() throws Exception {
		try (PoolFixture fixture = new PoolFixture(10000, 300)) {
			final SmtpTransportLease lease = fixture.claim();
			final CompletableFuture<Void> disposed = lease.getDisposalCompletion().toCompletableFuture();
			try {
				assertThatThrownBy(() -> disposed.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
			} finally {
				assertThat(lease.release()).isTrue();
			}
			disposed.get(3, TimeUnit.SECONDS);
		}
	}

	@Test
	void coreConnectionsStillExpireAndAreReplenishedAsynchronously() throws Exception {
		try (PoolFixture fixture = new PoolFixture(300, null, 1)) {
			final SmtpTransportLease lease = fixture.claim();
			final CompletableFuture<Void> disposed = lease.getDisposalCompletion().toCompletableFuture();
			final CountDownLatch replacementConnected = new CountDownLatch(1);
			fixture.connections.nextConnection = replacementConnected;
			assertThat(lease.release()).isTrue();
			disposed.get(3, TimeUnit.SECONDS);
			// No second claim drives this replacement: the pool maintains its configured core itself.
			assertThat(replacementConnected.await(3, TimeUnit.SECONDS)).isTrue();
		}
	}

	private static final class PoolFixture implements AutoCloseable {
		private final SmtpConnectionPoolClustered<String> pool;
		private final ResourceClusterAndPoolKey<String, Session> key;
		private final ConnectionEvents connections = new ConnectionEvents();

		private PoolFixture(final int idleMillis, final Integer creationMillis) throws Exception {
			this(idleMillis, creationMillis, 0);
		}

		private PoolFixture(final int idleMillis, final Integer creationMillis, final int coreSize) throws Exception {
			final Properties properties = new Properties();
			properties.setProperty("mail.transport.protocol", "smtp");
			properties.setProperty("mail.smtp.host", "idle-expiry.invalid");
			properties.put("idle-expiry.connections", connections);
			final Session session = Session.getInstance(properties);
			final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", IdleExpiryTransport.class.getName(), "test", "1");
			session.addProvider(provider);
			session.setProvider(provider);
			final BatchTransportPoolConfiguration.Builder settings = BatchTransportPoolConfiguration.builder()
					.withCorePoolSize(coreSize).withMaxPoolSize(1).withClaimTimeout(Duration.ofSeconds(2))
					.withExpireAfter(Duration.ofMillis(idleMillis));
			if (creationMillis != null) {
				settings.withExpireAfterCreation(Duration.ofMillis(creationMillis));
			}
			pool = new SmtpConnectionPoolClustered<>(PoolSettings.from(settings.build()).<String>toSmtpClusterConfig());
			key = new ResourceClusterAndPoolKey<>("idle-expiry", session);
			pool.registerResourcePool(key);
		}

		private SmtpTransportLease claim() throws Exception {
			return pool.claimTransport(key);
		}

		@Override
		public void close() throws Exception {
			pool.shutDown().get(5, TimeUnit.SECONDS);
		}
	}

	private static final class ConnectionEvents {
		private volatile CountDownLatch nextConnection;

		private void connected() {
			final CountDownLatch observer = nextConnection;
			if (observer != null) { observer.countDown(); }
		}
	}

	public static final class IdleExpiryTransport extends Transport {
		private volatile long closedAtNanos;
		public IdleExpiryTransport(final Session session, final URLName url) { super(session, url); }
		@Override protected boolean protocolConnect(final String host, final int port, final String user, final String password) {
			((ConnectionEvents) session.getProperties().get("idle-expiry.connections")).connected();
			return true;
		}
		@Override public void sendMessage(final Message message, final Address[] addresses) { }
		@Override public synchronized void close() throws MessagingException {
			closedAtNanos = System.nanoTime();
			super.close();
		}
	}
}
