package org.simplejavamail.internal.clisupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailRouteResult;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpProbe;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport.RecipientResult;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.config.ConfigLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Keeps command status, output ownership and invocation-only authentication separate from Mailer configuration. */
class CliProbeCommandTest {
	@Test
	@SuppressWarnings("unchecked")
	void aSkippedConnectionCheckStillIdentifiesTheCapturedRelay() {
		final MailerProvider.Lease lease = lease(report(false));
		final MailRouteResult<SmtpConnectionReport> route = mock(MailRouteResult.class);
		when(route.getSmtpHost()).thenReturn("secondary.example.org");
		when(route.getSmtpPort()).thenReturn(2525);
		when(route.getFailureDescription()).thenReturn("No longer available");
		final MailRouteReport<SmtpConnectionReport> report = mock(MailRouteReport.class);
		when(report.getRoutes()).thenReturn(List.of(route));
		final SmtpProbe<MailRouteReport<SmtpConnectionReport>, MailRouteReport<SmtpRecipientProbeReport>> routes = mock(SmtpProbe.class);
		when(lease.mailer().sync().probe().allRoutes()).thenReturn(routes);
		when(routes.connection()).thenReturn(report);
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final var result = execute(environment, "probe", "--all-routes");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).containsSubsequence("secondary.example.org:2525", "No longer available");
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	void anInterruptedInspectionExplainsWhySuccessfulRoutesStillGiveExitThree() {
		final SmtpConnectionReport successful = report(false);
		final MailerProvider.Lease lease = lease(successful);
		final MailRouteResult<SmtpConnectionReport> route = mock(MailRouteResult.class);
		when(route.getResult()).thenReturn(Optional.of(successful));
		final MailRouteReport<SmtpConnectionReport> report = mock(MailRouteReport.class);
		when(report.getRoutes()).thenReturn(List.of(route));
		when(report.isInterrupted()).thenReturn(true);
		final SmtpProbe<MailRouteReport<SmtpConnectionReport>, MailRouteReport<SmtpRecipientProbeReport>> routes = mock(SmtpProbe.class);
		when(lease.mailer().sync().probe().allRoutes()).thenReturn(routes);
		when(routes.connection()).thenReturn(report);
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final var result = execute(environment, "probe", "--all-routes");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).containsSubsequence("SMTP connection probe: SUCCESS", "inspection was interrupted");
		}
	}

	@ParameterizedTest
	@EnumSource(value = SmtpConnectionPhase.class, names = {"SETUP", "CLOSE"})
	void retainsPartialReportsWhenTheProbeFails(final SmtpConnectionPhase phase) {
		final SmtpConnectionReport report = report(true).toBuilder().failurePhase(phase)
				.failureDescription("Safe diagnostic description").build();
		final MailerProvider.Lease lease = lease(report);
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final CliExecutionResult result = execute(environment, "probe", "--authenticate");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).isEqualTo(report + System.lineSeparator()).contains("Failure at " + phase);
			assertThat(result.stderr()).isEmpty();
			verify(lease).close();
		}
	}

	@Test
	void unsupportedReportsAreCommandFailuresEvenWithoutAnException() {
		final SmtpConnectionReport report = report(false).toBuilder().supported(false).connected(false)
				.warnings(List.of("This provider has no probe adapter.")).build();
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease(report))) {
			final CliExecutionResult result = execute(environment, "probe");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).contains("UNSUPPORTED", "This provider has no probe adapter.");
		}
	}

	@Test
	void aStoppedUpgradeDoesNotPrintATlsFailure() {
		final SmtpConnectionReport stopped = report(false).toBuilder().startTlsAttempted(true).connected(false)
				.failureDescription("The connection check was interrupted.").build();
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease(stopped))) {
			final var result = execute(environment, "probe");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).contains("STARTTLS: not completed", "interrupted").doesNotContain("STARTTLS: failed");
			assertThat(result.stderr()).isEmpty();
		}
	}

	@Test
	void missingRequestedAuthenticationIsNotReportedAsSuccess() {
		final SmtpConnectionReport report = report(true).toBuilder().authenticated(false).build();
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease(report))) {
			final CliExecutionResult result = execute(environment, "probe", "--authenticate");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).contains("Authentication: not completed");
		}
	}

	@Test
	void authenticationDoesNotChangeTheReusableMailerProfileOrLeakToLaterRequests() {
		final List<CliMailerProfile> profiles = new ArrayList<>();
		final MailerProvider.Lease lease = lease(report(false));
		when(lease.mailer().sync().probe().withAuthentication().connection()).thenReturn(report(true));
		try (CliExecutionEnvironment environment = environment((profile, factory) -> { profiles.add(profile); return lease; })) {
			assertThat(execute(environment, "probe").stdout()).contains("Authentication: not requested");
			assertThat(execute(environment, "probe", "--authenticate").stdout()).contains("Authentication: succeeded");
			assertThat(execute(environment, "probe").stdout()).contains("Authentication: not requested");
			assertThat(profiles).hasSize(3).containsOnly(profiles.get(0));
		}
	}

	@Test
	void recipientHelpAndMissingAddressesDoNotOpenConnections() {
		final MailerProvider provider = mock(MailerProvider.class);
		try (CliExecutionEnvironment environment = environment(provider)) {
			assertThat(execute(environment, "probe-recipients", "--help").stdout())
					.contains("--sender", "--recipient", "--all-routes", "--authenticate");
			assertThat(execute(environment, "probe-recipients", "--sender", "sender@example.org").exitCode()).isEqualTo(2);
			assertThat(execute(environment, "probe-recipients", "--recipient", "bad address").exitCode()).isEqualTo(2);
			assertThat(execute(environment, "probe", "--recipient", "buyer@example.org").exitCode()).isEqualTo(2);
			verifyNoInteractions(provider);
		}
	}

	@Test
	void malformedRecipientSyntaxDoesNotEchoPrivateMailboxes() {
		final MailerProvider provider = mock(MailerProvider.class);
		try (CliExecutionEnvironment environment = environment(provider)) {
			for (String extra : List.of("warehouse@example.org", "--recipent=warehouse@example.org")) {
				final var error = execute(environment, "probe-recipients", "--recipient", "buyer@example.org", extra);
				assertThat(error.exitCode()).isEqualTo(CliExitCode.CLI_ERROR.code());
				assertThat(error.stderr()).doesNotContain("@example.org").contains("--recipient");
			}
			verifyNoInteractions(provider);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"private@example.org,other@example.org",
			"private@example.org (comment): buyer@example.org, auditor@example.org", "<private@example.org> auditor"})
	void explainsInvalidMailboxesByOptionAndPositionWithoutEchoingTheSample(final String malformedSender) {
		final MailerProvider provider = mock(MailerProvider.class);
		try (CliExecutionEnvironment environment = environment(provider)) {
			final CliExecutionResult sender = execute(environment, "probe-recipients", "--sender",
					malformedSender, "--recipient", "buyer@example.org");
			assertThat(sender.exitCode()).isEqualTo(CliExitCode.CLI_ERROR.code());
			assertThat(sender.stderr()).contains("--sender", "mailbox").doesNotContain("@example.org");
			final CliExecutionResult recipient = execute(environment, "probe-recipients",
					"--recipient", "buyer@example.org", "--recipient", "private address");
			assertThat(recipient.exitCode()).isEqualTo(CliExitCode.CLI_ERROR.code());
			assertThat(recipient.stderr()).contains("--recipient", "#2").doesNotContain("private", "@example.org");
			verifyNoInteractions(provider);
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {0, 1000})
	void keepsRefusalsAndUnansweredRecipientsVisibleBeyondTheAutomaticDisplayLimit(final int skipped) {
		final SmtpServerResponse accepted = new SmtpServerResponse(250, "250 2.1.5 OK");
		final List<RecipientResult> results = new ArrayList<>(Collections.nCopies(64,
				new RecipientResult("buyer@example.org", true, accepted)));
		results.add(new RecipientResult("private@example.org", true, new SmtpServerResponse(550, "550 5.7.1 private reply")));
		results.add(new RecipientResult("lost@example.org", true, null));
		results.addAll(Collections.nCopies(skipped, new RecipientResult("skipped@example.org", false, null)));
		final SmtpRecipientProbeReport report = SmtpRecipientProbeReport.builder()
				.connectionReport(report(false)).senderResponse(accepted).recipientResults(results).build();
		final MailerProvider.Lease lease = lease(report.getConnectionReport());
		when(lease.mailer().sync().probe().recipients(anyList())).thenReturn(report);
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final CliExecutionResult result = execute(environment, "probe-recipients", "--recipient", "buyer@example.org");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).containsSubsequence("Recipient #65: PERMANENTLY_REJECTED 550 5.7.1",
					"Recipient #66: UNKNOWN", "Recipients omitted: " + (2 + skipped)).doesNotContain("private", "@example.org");
			assertThat(result.stdout().lines().filter(line -> line.startsWith("Recipient #")).count()).isEqualTo(64);
			assertThat(result.stdout()).contains(skipped == 0 ? "Recipient #62: ACCEPTED" : "Recipient #67: NOT_ATTEMPTED");
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void suggestsTheSenderOptionOnlyForAMissingReturnAddress(final boolean missingSender) {
		final String reason = missingSender
				? "Cannot determine the return mailbox. Use withEnvelopeSender(...) or supply an Email with a sender."
				: "The relay must advertise DSN to check the required delivery notifications.";
		final SmtpRecipientProbeReport report = SmtpRecipientProbeReport.builder().connectionReport(report(false))
				.recipientResults(List.of(new RecipientResult("buyer@example.org", false, null)))
				.failureDescription(reason)
				.build();
		final MailerProvider.Lease lease = lease(report.getConnectionReport());
		when(lease.mailer().sync().probe().recipients(anyList())).thenReturn(report);
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final CliExecutionResult result = execute(environment, "probe-recipients", "--recipient", "buyer@example.org");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).doesNotContain("buyer@example.org", "withEnvelopeSender");
			if (missingSender) {
				assertThat(result.stdout()).contains("--sender");
			} else {
				assertThat(result.stdout()).contains(reason).doesNotContain("--sender");
			}
		}
	}

	@Test
	void helpAndInvalidArgumentsNeverAcquireAMailer() {
		final MailerProvider provider = mock(MailerProvider.class);
		try (CliExecutionEnvironment environment = environment(provider)) {
			assertThat(execute(environment, "--help").stdout()).contains("probe", "--authenticate");
			final CliExecutionResult help = execute(environment, "probe", "--help");
			assertThat(help.exitCode()).isZero();
			assertThat(help.stdout()).contains("--authenticate", "logging-only", "exit 0", "--mailer:withSMTPServer")
					.doesNotContain("--email:from");
			final CliExecutionResult optionHelp = execute(environment, "probe", "--authenticate--help");
			assertThat(optionHelp.exitCode()).isZero();
			assertThat(optionHelp.stdout().replaceAll("\\s+", " ")).contains("configured SMTP credentials", "Proxy authentication", "use core size 0");
			for (String[] arguments : List.of(new String[]{"send", "--authenticate"}, new String[]{"connect", "--authenticate"},
					new String[]{"validate", "--authenticate"}, new String[]{"probe", "--email:from", "sender@example.org"},
					new String[]{"probe", "--authenticate", "true"}, new String[]{"probe", "--mailer:async"})) {
				final CliExecutionResult invalid = execute(environment, arguments);
				assertThat(invalid.exitCode()).as(List.of(arguments).toString()).isEqualTo(CliExitCode.CLI_ERROR.code());
				assertThat(invalid.stdout()).isEmpty();
			}
			verifyNoInteractions(provider);
		}
	}

	@Test
	void oversizedReportsUseTheExistingBoundedOutputWithoutChangingTheExitCode() {
		final SmtpConnectionReport report = report(false).toBuilder()
				.warnings(Collections.nCopies(300, "Diagnostic note ".repeat(100))).build();
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease(report))) {
			final CliExecutionResult result = execute(environment, "probe");
			assertThat(result.exitCode()).isZero();
			assertThat(result.stdout()).startsWith("SMTP connection probe: SUCCESS").contains("[output truncated]");
			assertThat(result.stdout().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(256 * 1024);
			assertThat(result.stderr()).isEmpty();
		}
	}

	@Test
	void alreadyPrintedReportSurvivesALeaseCleanupFailure() {
		final MailerProvider.Lease lease = lease(report(false));
		doThrow(new IllegalStateException("Unable to close the Mailer")).when(lease).close();
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final CliExecutionResult result = execute(environment, "probe");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).contains("SMTP connection probe: SUCCESS");
			assertThat(result.stderr()).contains("Unable to close the Mailer");
		}
	}

	@Test
	void directProbeFailuresKeepTheExistingExceptionExitContractAndReleaseTheLease() {
		final MailerProvider.Lease lease = lease(report(false));
		when(lease.mailer().sync().probe().connection()).thenThrow(new IllegalStateException("Mailer is shut down"));
		try (CliExecutionEnvironment environment = environment((profile, factory) -> lease)) {
			final CliExecutionResult result = execute(environment, "probe");
			assertThat(result.exitCode()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).isEmpty();
			assertThat(result.stderr()).contains("Mailer is shut down");
			verify(lease).close();
		}
	}

	@Test
	void concurrentRequestsOwnTheirReportsAndWaitForLeaseRelease() throws Exception {
		final CountDownLatch bothProbing = new CountDownLatch(2);
		final CountDownLatch finish = new CountDownLatch(1);
		final List<AtomicInteger> closes = new CopyOnWriteArrayList<>();
		final Mailer mailer = mock(Mailer.class);
		final Mailer.Sync sync = mock(Mailer.Sync.class);
		when(mailer.sync()).thenReturn(sync);
		final SmtpProbe.Sync plain = mock(SmtpProbe.Sync.class);
		final SmtpProbe.Sync login = mock(SmtpProbe.Sync.class);
		when(sync.probe()).thenReturn(plain);
		when(plain.withAuthentication()).thenReturn(login);
		for (SmtpProbe.Sync probe : List.of(plain, login)) {
			when(probe.connection()).thenAnswer(invocation -> {
				bothProbing.countDown();
				assertThat(finish.await(15, SECONDS)).isTrue();
				return report(probe == login);
			});
		}
		final MailerProvider provider = (profile, factory) -> {
			final AtomicInteger closeCount = new AtomicInteger();
			closes.add(closeCount);
			return new MailerProvider.Lease() {
				@Override public Mailer mailer() { return mailer; }
				@Override public void close() { closeCount.incrementAndGet(); }
			};
		};
		final ExecutorService requests = Executors.newFixedThreadPool(2);
		try (CliExecutionEnvironment environment = environment(provider)) {
			final Future<CliExecutionResult> anonymous = requests.submit(() -> execute(environment, "probe"));
			final Future<CliExecutionResult> authenticated = requests.submit(() -> execute(environment, "probe", "--authenticate"));
			assertThat(bothProbing.await(15, SECONDS)).isTrue();
			assertThat(anonymous.isDone()).isFalse();
			assertThat(authenticated.isDone()).isFalse();
			assertThat(closes).hasSize(2).allSatisfy(count -> assertThat(count).hasValue(0));
			finish.countDown();
			final CliExecutionResult anonymousResult = anonymous.get(5, SECONDS);
			assertThat(anonymousResult.exitCode()).isZero();
			assertThat(anonymousResult.stdout()).isEqualTo(report(false) + System.lineSeparator());
			assertThat(anonymousResult.stderr()).isEmpty();
			final CliExecutionResult authenticatedResult = authenticated.get(5, SECONDS);
			assertThat(authenticatedResult.exitCode()).isZero();
			assertThat(authenticatedResult.stdout()).isEqualTo(report(true) + System.lineSeparator());
			assertThat(authenticatedResult.stderr()).isEmpty();
			assertThat(closes).hasSize(2).allSatisfy(count -> assertThat(count).hasValue(1));
			verify(plain).connection();
			verify(login).connection();
			verify(mailer, never()).async();
		} finally {
			finish.countDown();
			requests.shutdownNow();
		}
	}

	private static SmtpConnectionReport report(final boolean authenticate) {
		return SmtpConnectionReport.builder().host("smtp.example.org").port(587).protocol("smtp")
				.startedAt(Instant.EPOCH).completedAt(Instant.EPOCH.plusMillis(42)).supported(true).connected(true)
				.authenticationRequested(authenticate).authenticated(authenticate).warnings(List.of()).build();
	}

	private static MailerProvider.Lease lease(final SmtpConnectionReport report) {
		final Mailer mailer = mock(Mailer.class);
		final Mailer.Sync sync = mock(Mailer.Sync.class);
		when(mailer.sync()).thenReturn(sync);
		final SmtpProbe.Sync plain = mock(SmtpProbe.Sync.class);
		final SmtpProbe.Sync login = mock(SmtpProbe.Sync.class);
		when(sync.probe()).thenReturn(plain);
		when(plain.withAuthentication()).thenReturn(login);
		when(plain.connection()).thenReturn(report);
		when(login.connection()).thenReturn(report);
		final MailerProvider.Lease lease = mock(MailerProvider.Lease.class);
		when(lease.mailer()).thenReturn(mailer);
		return lease;
	}

	private static CliExecutionEnvironment environment(final MailerProvider provider) {
		return new CliExecutionEnvironment(ConfigLoader.builder().load(), provider);
	}

	private static CliExecutionResult execute(final CliExecutionEnvironment environment, final String... arguments) {
		return CliSupport.execute(arguments, Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
	}
}
