package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.internal.authenticatedsockssupport.common.SocksException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.*;
import static org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailurePublication.CHANGED_INCIDENT;
import static org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailurePublication.CLEANUP_FAILED;
import static org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailurePublication.FIRST_INCIDENT;
import static org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailurePublication.IGNORED;
import static org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailurePublication.REPEATED_FAILURE;

class ConnectionRecoveryTest {

    @Test
    void reportEachNewRestrictionOnceUntilAUsableConnectionClearsTheIncident() {
        final var recovery = new ConnectionRecovery();
        final var outage = new ConnectionSetupFailure(new ConnectException());
        final var auth = new ConnectionSetupFailure(new AuthenticationFailedException());
        final var cleanup = new ConnectionSetupFailure(new ConnectException());
        cleanup.addSuppressed(new IOException("release failed"));
        assertThat(recovery.observeConnection().recordFailedConnection(outage)).isEqualTo(FIRST_INCIDENT);
        assertThat(recovery.observeConnection().recordFailedConnection(auth)).isEqualTo(CHANGED_INCIDENT);
        assertThat(recovery.observeConnection().recordFailedConnection(outage)).isEqualTo(REPEATED_FAILURE);
        assertThat(recovery.observeConnection().recordFailedConnection(cleanup)).isEqualTo(CLEANUP_FAILED);
        assertThat(recovery.observeConnection().recordFailedConnection(cleanup)).isEqualTo(REPEATED_FAILURE);
        recovery.observeConnection().recordSuccessfulConnection();
        assertThat(recovery.observeConnection().recordFailedConnection(auth)).isEqualTo(FIRST_INCIDENT);
    }

    @Test
    void outstandingRestrictionsApplyTogetherEvenWhenEveryAttemptFailsDifferently() {
        final var recovery = new ConnectionRecovery(() -> 0);
        final var auth = new ConnectionSetupFailure(new AuthenticationFailedException());
        final var cert = new ConnectionSetupFailure(new CertificateException());
        final var outage = new ConnectionSetupFailure(new ConnectException());
        final var policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true);
        recovery.observeConnection().recordFailedConnection(auth);
        final var earlier = recovery.eligibility(policy.build());
        recovery.observeConnection().recordFailedConnection(cert);
        recovery.observeConnection().recordFailedConnection(outage);
        assertThat(earlier.maySkip()).as("a passive answer is a snapshot").isTrue();
        assertThatThrownBy(() -> recovery.openVisit(policy.build())).hasCause(cert);
        policy.withFailoverOnCertificateVerificationFailure(true);
        assertThat(recovery.eligibility(policy.build()).maySkip()).isTrue();
        policy.withFailoverOnAuthenticationFailure(false);
        assertThatThrownBy(() -> recovery.openVisit(policy.build())).hasCause(auth);
        recovery.observeConnection().recordSuccessfulConnection();
        assertThat(recovery.eligibility(policy.build()).isReady()).isTrue();
    }

    @Test
    void aRepeatedClusterNeedsPermissionForEveryKindOfFailureInThePass() {
        final var history = new ConnectionSetupFailure.FailureHistory();
        final var authentication = new ConnectionSetupFailure(new AuthenticationFailedException());
        final var certificate = new ConnectionSetupFailure(new CertificateException());
        history.record(authentication);
        history.record(certificate);
        history.record(new ConnectionSetupFailure(new ConnectException()));

        final var policy = FailoverPolicy.builder();
        assertThat(history.blockingFailure(policy.withFailoverOnAuthenticationFailure(true).build())).isSameAs(certificate);
        assertThat(history.blockingFailure(policy.withFailoverOnCertificateVerificationFailure(true).build())).isNull();
        assertThat(history.blockingFailure(policy.withFailoverOnAuthenticationFailure(false).build())).isSameAs(authentication);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void proxyAuthenticationEvidenceSurvivesProviderWrappingAndEachCachedPolicy(final boolean nextException,
            final boolean cleanupFailed) throws Exception {
        final SocksException rejection = new SocksException("proxy rejected credentials",
                new AuthenticationFailedException("SOCKS proxy rejected username/password authentication"));
        if (cleanupFailed) { rejection.addSuppressed(new IOException("physical socket cleanup failed")); }
        final SocketException socketFailure = new SocketException("outer connection symptom");
        socketFailure.initCause(rejection);
        final Exception providerFailure;
        if (nextException) {
            final MessagingException mailFailure = new MessagingException("provider could not connect");
            mailFailure.setNextException(socketFailure);
            providerFailure = mailFailure;
        } else { providerFailure = new IOException("provider could not connect", socketFailure); }
        final ConnectionSetupFailure classified = new ConnectionSetupFailure(providerFailure);

        for (final boolean authentication : new boolean[] {false, true}) {
            for (final boolean certificate : new boolean[] {false, true}) {
                final FailoverPolicy policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(authentication)
                        .withFailoverOnCertificateVerificationFailure(certificate).build();
                assertThat(classified.allowsFailover(policy)).as("auth=%s, certificate=%s, cleanupFailed=%s",
                        authentication, certificate, cleanupFailed).isEqualTo(authentication && !cleanupFailed);
            }
        }

        final ConnectionRecovery recovery = new ConnectionRecovery(() -> 0);
        recovery.observeConnection().recordFailedConnection(classified);
        final FailoverPolicy permitted = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1))
                .withFailoverOnAuthenticationFailure(true).build();
        if (cleanupFailed) {
            assertThatThrownBy(() -> recovery.openVisit(permitted)).isInstanceOf(MailerException.class);
        } else {
            try (ConnectionRecovery.ConnectionRecoveryVisit cached = recovery.openVisit(permitted)) {
                assertThat(cached.shouldAttemptConnection()).isFalse();
                assertThat(cached.skipped.latest).isSameAs(classified);
            }
        }
        final FailoverPolicy strict = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1))
                .withFailoverOnCertificateVerificationFailure(true).build();
        assertThatThrownBy(() -> recovery.openVisit(strict)).isInstanceOf(MailerException.class);
    }

	@ParameterizedTest
	@CsvSource({"false,false", "false,true", "true,false", "true,true"})
	void concurrentSuccessWinsOverFailureInEitherCompletionAndStartOrder(final boolean successFinishesFirst, final boolean successStartsFirst) {
		final ConnectionRecovery recovery = new ConnectionRecovery();
		recovery.enableCoordinatedFailover();
		final ConnectionRecovery.ConnectionRecoveryObservation first = recovery.observeConnection();
		final ConnectionRecovery.ConnectionRecoveryObservation second = recovery.observeConnection();
		final ConnectionRecovery.ConnectionRecoveryObservation successful = successStartsFirst ? first : second;
		final ConnectionRecovery.ConnectionRecoveryObservation failed = successStartsFirst ? second : first;
		final ConnectionSetupFailure refused = new ConnectionSetupFailure(new ConnectException());
		if (successFinishesFirst) {
			assertThat(successful.recordSuccessfulConnection()).isFalse();
			assertThat(failed.recordFailedConnection(refused)).isEqualTo(IGNORED);
		} else {
			assertThat(failed.recordFailedConnection(refused)).isEqualTo(FIRST_INCIDENT);
			assertThat(successful.recordSuccessfulConnection()).isTrue();
		}
		assertThat(recovery.allowsBackgroundConnections()).isTrue();
		try (ConnectionRecovery.ConnectionRecoveryVisit next = recovery.openVisit(FailoverPolicy.builder().build())) {
			assertThat(next.shouldAttemptConnection()).isTrue();
			assertThat(next.skipped).isNull();
		}
	}

	@Test
	void startingADueRecheckRetiresResultsFromEarlierConnectionWork() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		final ConnectionRecovery.ConnectionRecoveryObservation oldSuccess = recovery.observeConnection();
		final ConnectionRecovery.ConnectionRecoveryObservation oldFailure = recovery.observeConnection();
		clock.set(10);
		try (ConnectionRecovery.ConnectionRecoveryVisit recheck = recovery.openVisit(policy)) {
			assertThat(recheck.shouldAttemptConnection()).isTrue();
			final ConnectionRecovery.ConnectionRecoveryObservation current = recheck.observeConnection();
			assertThat(oldSuccess.recordSuccessfulConnection()).isFalse();
			assertThat(oldFailure.recordFailedConnection(new ConnectionSetupFailure(new AuthenticationFailedException())))
					.isEqualTo(IGNORED);
			assertThat(recovery.allowsBackgroundConnections()).isFalse();
			assertThat(current.recordSuccessfulConnection()).isTrue();
		}
		assertThat(recovery.allowsBackgroundConnections()).isTrue();
	}

	@Test
	void workStartedAfterRecoveryDoesNotBelongToTheEarlierRecheck() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		clock.set(10);
		final ConnectionRecovery.ConnectionRecoveryVisit recheck = recovery.openVisit(policy);
		recovery.observeConnection().recordSuccessfulConnection();
		final ConnectionRecovery.ConnectionRecoveryObservation newConnection = recovery.observeConnection();
		recheck.close();
		assertThat(newConnection.recordFailedConnection(new ConnectionSetupFailure(new ConnectException())))
				.isEqualTo(FIRST_INCIDENT);
		assertThat(recovery.allowsBackgroundConnections()).isFalse();
	}

	@Test
	void oneObservationCannotPublishBothFailureAndSuccess() {
		final ConnectionRecovery recovery = new ConnectionRecovery();
		recovery.enableCoordinatedFailover();
		final ConnectionRecovery.ConnectionRecoveryObservation connection = recovery.observeConnection();
		assertThat(connection.recordFailedConnection(new ConnectionSetupFailure(new ConnectException())))
				.isEqualTo(FIRST_INCIDENT);
		assertThat(connection.recordSuccessfulConnection()).isFalse();
		assertThat(recovery.allowsBackgroundConnections()).isFalse();
	}

	@Test
	void oldSuccessCannotEraseAFailureThatBeganAfterRecovery() {
		final ConnectionRecovery recovery = new ConnectionRecovery();
		recovery.enableCoordinatedFailover();
		final ConnectionRecovery.ConnectionRecoveryObservation oldSuccess = recovery.observeConnection();
		recovery.observeConnection().recordSuccessfulConnection();
		final ConnectionSetupFailure newFailure = new ConnectionSetupFailure(new ConnectException());
		recovery.observeConnection().recordFailedConnection(newFailure);
		assertThat(oldSuccess.recordSuccessfulConnection()).isFalse();
		try (ConnectionRecovery.ConnectionRecoveryVisit waiting = recovery.openVisit(FailoverPolicy.builder().build())) {
			assertThat(waiting.shouldAttemptConnection()).isFalse();
			assertThat(waiting.skipped.latest).isSameAs(newFailure);
		}
	}

	@Test
	void configuredRoutesSuppressBackgroundRetriesEvenBeforeTheFirstSend() {
		final ConnectionRecovery recovery = new ConnectionRecovery();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		recovery.enableCoordinatedFailover();
		assertThat(recovery.allowsBackgroundConnections()).isFalse();
		final ConnectionRecovery independent = new ConnectionRecovery();
		independent.enableCoordinatedFailover();
		assertThat(independent.allowsBackgroundConnections()).isTrue();
		recovery.observeConnection().recordSuccessfulConnection();
		assertThat(recovery.allowsBackgroundConnections()).isTrue();
	}

	@Test
	void maximumFiniteDelayKeepsItsOriginalDeadlineAcrossClockWrap() {
		final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 3);
		final var recovery = new ConnectionRecovery(clock::get);
		final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(Long.MAX_VALUE)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		final var waiting = recovery.eligibility(policy);
		clock.addAndGet(8);
		assertThat(waiting.remainingDelayNanos()).isEqualTo(Long.MAX_VALUE - 8);
		clock.addAndGet(Long.MAX_VALUE - 8);
		assertThat(waiting.remainingDelayNanos()).isZero();
		try (var recheck = recovery.openVisit(policy)) {
			assertThat(recheck.shouldAttemptConnection()).isTrue();
			assertThat(recovery.eligibility(policy).remainingDelayNanos()).isEqualTo(Long.MAX_VALUE);
		}
	}

	@Test
	void aClaimRechecksThePolicyAgainstTheLatestObservation() {
		final var clock = new AtomicLong();
		final var recovery = new ConnectionRecovery(clock::get);
		final var strict = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		final var permissive = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build();
		final var previous = recovery.eligibility(strict);
		assertThat(previous.permitsSelection()).isTrue();
		final var denial = new ConnectionSetupFailure(new AuthenticationFailedException());
		recovery.observeConnection().recordFailedConnection(denial);
		assertThatThrownBy(() -> recovery.openVisit(strict)).hasCause(denial).hasMessageContaining("policy");
		try (var skip = recovery.openVisit(permissive)) {
			assertThat(skip.shouldAttemptConnection()).isFalse();
			assertThat(skip.skipped.latest).isSameAs(denial);
		}
		final var cleanup = new ConnectionSetupFailure(new AuthenticationFailedException());
		cleanup.addSuppressed(new IOException("disposal failed"));
		recovery.observeConnection().recordFailedConnection(cleanup);
		for (var policy : new FailoverPolicy[]{strict, permissive}) {
			assertThatThrownBy(() -> recovery.eligibility(policy).permitsSelection()).hasCause(cleanup).hasMessageContaining("cleanup");
			assertThatThrownBy(() -> recovery.openVisit(policy)).hasCause(cleanup).hasMessageContaining("cleanup");
		}
		assertThat(previous.permitsSelection()).isTrue();
	}

	@Test
	void connectionChangesWakeOtherCallersOutsideTheRecoveryMonitor() {
		final var clock = new AtomicLong();
		final var recovery = new ConnectionRecovery(clock::get);
		final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(1)).build();
		final var changes = new AtomicLong();
		final Runnable remove = recovery.observeChanges(() -> {
			assertThat(Thread.holdsLock(recovery)).isFalse();
			changes.incrementAndGet();
		});
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		clock.incrementAndGet();
		try (var abandoned = recovery.openVisit(policy)) {
			assertThat(abandoned.shouldAttemptConnection()).isTrue();
		}
		try (var visit = recovery.openVisit(policy)) {
			visit.observeConnection().recordSuccessfulConnection();
		}
		remove.run();
		assertThat(changes).hasValue(5);
	}

	@Test
	void capacityInspectionUsesTheCallersPolicyAndLeavesTheRecheckForASend() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy strict = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		final FailoverPolicy permissive = FailoverPolicy.builder()
				.withPrimaryRecheckInterval(Duration.ofNanos(10))
				.withFailoverOnAuthenticationFailure(true)
				.build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new AuthenticationFailedException()));

		final ConnectionRecovery.Eligibility duringBackoff = recovery.eligibility(permissive);
		assertThat(duringBackoff.remainingDelayNanos()).isEqualTo(10);
		assertThat(duringBackoff.maySkip()).isTrue();
		assertThat(recovery.eligibility(strict).maySkip()).isFalse();

		clock.set(10);
		assertThat(recovery.eligibility(strict).remainingDelayNanos()).isZero();
		try (ConnectionRecovery.ConnectionRecoveryVisit visit = recovery.openVisit(strict)) {
			assertThat(visit.shouldAttemptConnection()).isTrue();
			assertThat(recovery.eligibility(permissive).remainingDelayNanos()).isEqualTo(Long.MAX_VALUE);
			visit.observeConnection().recordSuccessfulConnection();
		}
		assertThat(recovery.eligibility(permissive).maySkip()).isFalse();
		assertThat(duringBackoff.maySkip()).isTrue();
	}

	@Test
	void strictPolicyCanRecheckItsPrimaryWithoutPermittingAuthenticationFailover() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new AuthenticationFailedException()));
		assertThatThrownBy(() -> recovery.openVisit(policy)).isInstanceOf(MailerException.class);
		clock.set(10);
		try (ConnectionRecovery.ConnectionRecoveryVisit visit = recovery.openVisit(policy)) {
			assertThat(visit.shouldAttemptConnection()).isTrue();
			assertThatThrownBy(() -> recovery.openVisit(policy)).isInstanceOf(MailerException.class);
			recovery.observeConnection().recordSuccessfulConnection();
		}
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isTrue();
	}

	@Test
	void withoutFailoverBackgroundRecoveryRemainsEnabledAndIncidentLoggingIsDeduplicated() {
		final ConnectionRecovery recovery = new ConnectionRecovery();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		assertThat(recovery.allowsBackgroundConnections()).isTrue();
		assertThat(recovery.openVisit(null).shouldAttemptConnection()).isTrue();
		final var policy = FailoverPolicy.builder().build();
		final var first = recovery.eligibility(policy).skippedIncident();
		assertThat(recovery.markFailoverReported(first)).isTrue();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		assertThat(recovery.markFailoverReported(recovery.eligibility(policy).skippedIncident())).isFalse();
		recovery.observeConnection().recordSuccessfulConnection();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		assertThat(recovery.markFailoverReported(first)).as("late notice from a recovered incident").isFalse();
		assertThat(recovery.markFailoverReported(recovery.eligibility(policy).skippedIncident())).isTrue();
	}

	@Test
	void onlyOneDueRecheckRunsAndItsCancellationFencesLateResults() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException()));
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isFalse();
		assertThat(recovery.allowsBackgroundConnections()).isFalse();
		clock.set(10);
		final ConnectionRecovery.ConnectionRecoveryVisit cancelledRecheck = recovery.openVisit(policy);
		assertThat(cancelledRecheck.shouldAttemptConnection()).isTrue();
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isFalse();
		final ConnectionRecovery.ConnectionRecoveryObservation abandonedConnection = cancelledRecheck.observeConnection();
		cancelledRecheck.close();
		try (ConnectionRecovery.ConnectionRecoveryVisit replacementRecheck = recovery.openVisit(policy)) {
			assertThat(replacementRecheck.shouldAttemptConnection()).isTrue();
			final ConnectionRecovery.ConnectionRecoveryObservation replacementConnection = replacementRecheck.observeConnection();
			abandonedConnection.recordSuccessfulConnection();
			assertThat(recovery.allowsBackgroundConnections()).isFalse();
			assertThat(replacementConnection.recordSuccessfulConnection()).isTrue();
			assertThat(recovery.allowsBackgroundConnections()).isTrue();
		}
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isTrue();
	}

	@Test
	void cancellingAfterAFailedRetryFencesItsLateSuccessWithoutDiscardingTheReplacementFailure() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryConnectionAttempts(2)
				.withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException("initial outage")));
		clock.set(10);
		final ConnectionRecovery.ConnectionRecoveryVisit cancelledRecheck = recovery.openVisit(policy);
		cancelledRecheck.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException("first retry failed")));
		final ConnectionRecovery.ConnectionRecoveryObservation lateRetryConnection = cancelledRecheck.observeConnection();
		cancelledRecheck.close();

		clock.set(20);
		final ConnectionSetupFailure replacementFailure = new ConnectionSetupFailure(new ConnectException("replacement failed"));
		try (ConnectionRecovery.ConnectionRecoveryVisit replacementRecheck = recovery.openVisit(policy)) {
			assertThat(replacementRecheck.shouldAttemptConnection()).isTrue();
			final ConnectionRecovery.ConnectionRecoveryObservation replacementConnection = replacementRecheck.observeConnection();
			assertThat(lateRetryConnection.recordSuccessfulConnection()).isFalse();
			replacementConnection.recordFailedConnection(replacementFailure);
		}
		try (ConnectionRecovery.ConnectionRecoveryVisit waitingVisit = recovery.openVisit(policy)) {
			assertThat(waitingVisit.shouldAttemptConnection()).isFalse();
			assertThat(waitingVisit.skipped.latest).isSameAs(replacementFailure);
		}
		assertThat(recovery.allowsBackgroundConnections()).isFalse();
	}

	@Test
	void cancellingAfterAFailedRetryFencesItsLateFailureWithoutDiscardingTheReplacementSuccess() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryConnectionAttempts(2)
				.withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException("initial outage")));
		clock.set(10);
		final ConnectionRecovery.ConnectionRecoveryVisit cancelledRecheck = recovery.openVisit(policy);
		cancelledRecheck.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new ConnectException("first retry failed")));
		final ConnectionRecovery.ConnectionRecoveryObservation lateRetryConnection = cancelledRecheck.observeConnection();
		cancelledRecheck.close();

		clock.set(20);
		try (ConnectionRecovery.ConnectionRecoveryVisit replacementRecheck = recovery.openVisit(policy)) {
			assertThat(replacementRecheck.shouldAttemptConnection()).isTrue();
			final ConnectionRecovery.ConnectionRecoveryObservation replacementConnection = replacementRecheck.observeConnection();
			// Closing the retired owner again must not cancel the replacement's observation.
			cancelledRecheck.close();
			lateRetryConnection.recordFailedConnection(new ConnectionSetupFailure(new AuthenticationFailedException("cancelled retry failed late")));
			assertThat(replacementConnection.recordSuccessfulConnection()).isTrue();
		}
		assertThat(recovery.allowsBackgroundConnections()).isTrue();
		try (ConnectionRecovery.ConnectionRecoveryVisit healthyVisit = recovery.openVisit(policy)) {
			assertThat(healthyVisit.shouldAttemptConnection()).isTrue();
			assertThat(healthyVisit.skipped).isNull();
		}
	}

	@Test
	void backoffIsCappedAndEachPolicyIsAppliedToSharedFacts() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10))
				.withPrimaryRecheckBackoff(3, Duration.ofNanos(50)).build();
		final ConnectionSetupFailure refused = new ConnectionSetupFailure(new ConnectException());
		recovery.observeConnection().recordFailedConnection(refused);
		clock.set(10);
		try (ConnectionRecovery.ConnectionRecoveryVisit ignoredVisit = recovery.openVisit(policy)) {
			ignoredVisit.observeConnection().recordFailedConnection(refused);
		}
		clock.set(39);
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isFalse();
		clock.set(40);
		try (ConnectionRecovery.ConnectionRecoveryVisit recheckVisit = recovery.openVisit(policy)) {
			assertThat(recheckVisit.shouldAttemptConnection()).isTrue();
			recheckVisit.observeConnection().recordFailedConnection(refused);
		}
		clock.set(89);
		assertThat(recovery.openVisit(policy).shouldAttemptConnection()).isFalse();
		clock.set(90);
		try (ConnectionRecovery.ConnectionRecoveryVisit cappedRecheckVisit = recovery.openVisit(policy)) {
			assertThat(cappedRecheckVisit.shouldAttemptConnection()).isTrue();
		}

		recovery.observeConnection().recordFailedConnection(new ConnectionSetupFailure(new AuthenticationFailedException("credentials")));
		assertThatThrownBy(() -> recovery.openVisit(policy)).isInstanceOf(MailerException.class).hasMessageContaining("No new connection");
		assertThat(recovery.openVisit(FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).shouldAttemptConnection()).isFalse();
	}

	@Test
	void onlyFailedRecheckVisitsAdvanceBackoffAndSuccessfulRecoveryResetsIt() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryConnectionAttempts(3)
				.withPrimaryRecheckInterval(Duration.ofNanos(10)).withPrimaryRecheckBackoff(2, Duration.ofNanos(50)).build();
		final ConnectionSetupFailure refused = new ConnectionSetupFailure(new ConnectException());
		try (ConnectionRecovery.ConnectionRecoveryVisit initialVisit = recovery.openVisit(policy)) {
			assertThat(initialVisit.shouldAttemptConnection()).isTrue();
			for (int attempt = 0; attempt < policy.getPrimaryConnectionAttempts(); attempt++) {
				initialVisit.observeConnection().recordFailedConnection(refused);
			}
		}
		assertRecheckEligibility(recovery, policy, clock, 9, false);
		final long[] recheckTimes = {10, 30, 70, 120};
		final long[] nextIntervals = {20, 40, 50, 50};
		for (int recheckNumber = 0; recheckNumber < recheckTimes.length; recheckNumber++) {
			final long recheckAt = recheckTimes[recheckNumber];
			clock.set(recheckAt);
			try (ConnectionRecovery.ConnectionRecoveryVisit recheck = recovery.openVisit(policy)) {
				assertThat(recheck.shouldAttemptConnection()).isTrue();
				for (int attempt = 0; attempt < policy.getPrimaryConnectionAttempts(); attempt++) {
					recheck.observeConnection().recordFailedConnection(refused);
				}
			}
			assertRecheckEligibility(recovery, policy, clock, recheckAt + nextIntervals[recheckNumber] - 1, false);
		}
		clock.set(170);
		try (ConnectionRecovery.ConnectionRecoveryVisit recovered = recovery.openVisit(policy)) {
			assertThat(recovered.shouldAttemptConnection()).isTrue();
			recovery.observeConnection().recordSuccessfulConnection();
		}
		recovery.observeConnection().recordFailedConnection(refused);
		assertRecheckEligibility(recovery, policy, clock, 179, false);
		assertRecheckEligibility(recovery, policy, clock, 180, true);
	}

	@Test
	void cancelledRecheckRetriesCannotAdvanceTheNextRecoveryInterval() {
		final AtomicLong clock = new AtomicLong();
		final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10))
				.withPrimaryRecheckBackoff(2, Duration.ofNanos(100)).build();
		final ConnectionSetupFailure refused = new ConnectionSetupFailure(new ConnectException());
		recovery.observeConnection().recordFailedConnection(refused);
		clock.set(10);
		final ConnectionRecovery.ConnectionRecoveryVisit cancelled = recovery.openVisit(policy);
		cancelled.observeConnection().recordFailedConnection(refused);
		final ConnectionRecovery.ConnectionRecoveryObservation lateRetry = cancelled.observeConnection();
		cancelled.close();
		clock.set(20);
		lateRetry.recordFailedConnection(refused);
		assertRecheckEligibility(recovery, policy, clock, 29, false);
		assertRecheckEligibility(recovery, policy, clock, 30, true);
	}

	private static void assertRecheckEligibility(final ConnectionRecovery recovery, final FailoverPolicy policy,
			final AtomicLong clock, final long now, final boolean eligible) {
		clock.set(now);
		try (ConnectionRecovery.ConnectionRecoveryVisit visit = recovery.openVisit(policy)) {
			assertThat(visit.shouldAttemptConnection()).as("recheck eligibility at %s", now).isEqualTo(eligible);
		}
	}
}
