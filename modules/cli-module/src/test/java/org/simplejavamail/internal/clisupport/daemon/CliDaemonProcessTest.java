package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.subethamail.smtp.server.SMTPServer;
import org.subethamail.smtp.server.Session;
import org.subethamail.smtp.server.SessionHandler;
import org.subethamail.wiser.Wiser;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class CliDaemonProcessTest {
	@TempDir
	Path stateRoot;

	@Test
	@ResourceLock(Resources.SYSTEM_PROPERTIES)
	void startStatusRoutedValidationMailerReuseAndStopWorkOverLoopback() throws Exception {
		final Invocation absent = invoke(true, "daemon", "status", "--daemon-instance=integration");
		assertThat(absent.exitCode).as(absent.output).isEqualTo(CliExitCode.DAEMON_ABSENT.code());

		final Invocation start = invoke(true, "daemon", "start", "--daemon-instance=integration");
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final String[] primaryProfile = withLoggingOnlyMode(validationArguments("localhost"));
			final String[] otherHostProfile = withLoggingOnlyMode(validationArguments("smtp.other.example"));
			final Invocation first = invoke(true, primaryProfile);
			assertThat(first.exitCode).as(first.output).isZero();
			final Invocation second = invoke(true, primaryProfile);
			assertThat(second.exitCode).as(second.output).isZero();
			final Invocation otherProfile = invoke(true, otherHostProfile);
			assertThat(otherProfile.exitCode).as(otherProfile.output).isZero();
			final String password = "daemon-password-" + UUID.randomUUID();
			final String body = "daemon-body-" + UUID.randomUUID();
			final String[] secretProfile = withLoggingOnlyMode(secretValidationArguments(password, body));
			final Invocation secretBearing = invoke(true, secretProfile);
			assertThat(secretBearing.exitCode).as(secretBearing.output).isZero();
			assertDaemonMailerCount("integration", 0);
			final DaemonClient statusClient = statusClient("integration");

			// Real sends construct the retained Mailers; validation only leases a ready matching profile.
			final Invocation primarySend = invoke(true, asSendCommand(primaryProfile));
			assertThat(primarySend.exitCode).as(primarySend.output).isZero();
			assertDaemonMailerCount(statusClient, 1);
			final Invocation readyPrimary = invoke(true, primaryProfile);
			assertThat(readyPrimary.exitCode).as(readyPrimary.output).isZero();
			final Invocation stillColdOtherHost = invoke(true, otherHostProfile);
			assertThat(stillColdOtherHost.exitCode).as(stillColdOtherHost.output).isZero();
			assertDaemonMailerCount(statusClient, 1);

			final Invocation otherHostSend = invoke(true, asSendCommand(otherHostProfile));
			assertThat(otherHostSend.exitCode).as(otherHostSend.output).isZero();
			assertDaemonMailerCount(statusClient, 2);
			final Invocation readyOtherHost = invoke(true, otherHostProfile);
			assertThat(readyOtherHost.exitCode).as(readyOtherHost.output).isZero();
			final Invocation stillColdSecret = invoke(true, secretProfile);
			assertThat(stillColdSecret.exitCode).as(stillColdSecret.output).isZero();
			assertDaemonMailerCount(statusClient, 2);

			// Logging-only sends log their body, so seed this profile without the validation-only secret body.
			final Invocation secretProfileSend = invoke(true,
					asSendCommand(withLoggingOnlyMode(secretValidationArguments(password, "Mailer seed"))));
			assertThat(secretProfileSend.exitCode).as(secretProfileSend.output).isZero();
			assertDaemonMailerCount(statusClient, 3);
			final Invocation readySecret = invoke(true, secretProfile);
			assertThat(readySecret.exitCode).as(readySecret.output).isZero();

			assertDaemonMailerCount(statusClient, 3);
			try (java.util.stream.Stream<Path> files = Files.walk(stateRoot)) {
				for (Path file : files.filter(Files::isRegularFile)
						.filter(path -> !path.getFileName().toString().equals("instance.lock")).toList()) {
					final String contents = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
					assertThat(contents).as(file.toString()).doesNotContain(password, body);
				}
			}
		} finally {
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=integration");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}

		final Invocation stopped = invoke(true, "daemon", "status", "--daemon-instance=integration");
		assertThat(stopped.exitCode).as(stopped.output).isEqualTo(CliExitCode.DAEMON_ABSENT.code());
	}

	@Test
	void daemonValidationLoadsExactEmlFromAFile() throws Exception {
		final Path exactEml = stateRoot.resolve("daemon-exact.eml");
		Files.writeString(exactEml, "Message-ID: <daemon-exact@simplejavamail.org>\r\n"
				+ "Subject: Daemon exact EML\r\n"
				+ "\r\n"
				+ "body\r\n", StandardCharsets.US_ASCII);
		final Invocation start = invoke(true, "daemon", "start", "--daemon-instance=exact-eml");
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final Invocation validation = invoke(true,
					"validate", "--daemon=require", "--daemon-instance=exact-eml",
					"--email:startingFromExactEml", exactEml.toString(),
					"--email:withEnvelopeRecipients", "recipient@example.org",
					"--mailer:withSMTPServer", "unreachable.example.invalid", "25");

			assertThat(validation.exitCode).as(validation.output).isZero();
		} finally {
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=exact-eml");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	@Test
	void acquireShorthandStartsTheSelectedDaemonBeforeExecuting() throws Exception {
		final String[] command = validationArguments("localhost");
		command[1] = "-d";
		command[2] = "--daemon-instance=acquire";
		final Invocation acquired = invoke(true, command);
		assertThat(acquired.exitCode).as(acquired.output).isZero();
		try {
			final Invocation status = invoke(true, "daemon", "status", "--daemon-instance=acquire");
			assertThat(status.exitCode).as(status.output).isZero();
			assertThat(status.output).contains("state=READY", "transport=TCP", "mailers=0", "recentRequests=1");
		} finally {
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=acquire");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	@Test
	void prefersUnixDomainSocketsWhenTheRuntimeSupportsThem() throws Exception {
		final Invocation start = invoke(false, "daemon", "start", "--daemon-instance=unix");
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final Invocation status = invoke(false, "daemon", "status", "--daemon-instance=unix");
			assertThat(status.exitCode).as(status.output).isZero();
			assertThat(status.output).contains("transport=UNIX");
		} finally {
			final Invocation stop = invoke(false, "daemon", "stop", "--daemon-instance=unix");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	@Test
	void managementAndRoutedClientsUseTheThinBootstrapWithoutLoadingTheMailStack() throws Exception {
		final List<String> command = command(true,
				new String[] { "daemon", "status", "--daemon-instance=thin-bootstrap" });
		command.add(1, "-Xlog:class+load=info");
		final Invocation status = invoke(command);

		assertThat(status.exitCode).as(status.output).isEqualTo(CliExitCode.DAEMON_ABSENT.code());
		assertThinClassLoading(status);

		final Invocation start = invoke(true, "daemon", "start", "--daemon-instance=thin-bootstrap");
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final List<String> routedCommand = command(true, validationArguments("localhost", "thin-bootstrap"));
			routedCommand.add(1, "-Xlog:class+load=info");
			final Invocation routed = invoke(routedCommand);
			assertThat(routed.exitCode).as(routed.output).isZero();
			assertThinClassLoading(routed);
		} finally {
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=thin-bootstrap");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	@Test
	void repeatedDaemonSendsReuseTheSameSmtpConnection() throws Exception {
		final AtomicInteger acceptedSessions = new AtomicInteger();
		final Wiser smtp = Wiser.create(SMTPServer.port(0).hostName("localhost").sessionHandler(new SessionHandler() {
			@Override
			public SessionAcceptance accept(final Session session) {
				acceptedSessions.incrementAndGet();
				return SessionAcceptance.success();
			}

			@Override
			public void onSessionEnd(final Session session) {
			}
		}));
		smtp.start();
		Invocation start = null;
		try {
			start = invoke(true, "daemon", "start", "--daemon-instance=smtp-pool");
			assertThat(start.exitCode).as(start.output).isZero();
			final int smtpPort = smtp.getServer().getPortAllocated();
			final Invocation first = invoke(true, sendArguments(smtpPort, "first"));
			final Invocation second = invoke(true, sendArguments(smtpPort, "second"));
			assertThat(first.exitCode).as(first.output).isZero();
			assertThat(second.exitCode).as(second.output).isZero();
			assertThat(smtp.getMessages()).hasSize(2);
			assertThat(acceptedSessions).hasValue(1);
			final Invocation connect = invoke(true, connectArguments(smtpPort));
			assertThat(connect.exitCode).as(connect.output).isZero();
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=smtp-pool");
				assertThat(stop.exitCode).as(stop.output).isZero();
			}
			smtp.stop();
		}
	}

	@Test
	void concurrentDaemonRequestsKeepBothSynchronousSendsInFlight() throws Exception {
		final CountDownLatch bothSending = new CountDownLatch(2);
		final CountDownLatch releaseSends = new CountDownLatch(1);
		// Hold each send at RCPT so both requests must be in SMTP submission at once.
		final Wiser smtp = Wiser.accepter((sender, recipient) -> {
			bothSending.countDown();
			try {
				assertThat(releaseSends.await(25, TimeUnit.SECONDS)).isTrue();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				throw new AssertionError(interrupted);
			}
			return true;
		}).server(SMTPServer.port(0).hostName("localhost"));
		final ExecutorService clients = Executors.newFixedThreadPool(2);
		smtp.start();
		Invocation start = null;
		try {
			start = invoke(true, "daemon", "start", "--daemon-instance=smtp-pool");
			assertThat(start.exitCode).as(start.output).isZero();
			final List<Future<Invocation>> sends = new ArrayList<>();
			for (int index = 0; index < 2; index++) {
				final List<String> arguments = new ArrayList<>(Arrays.asList(sendArguments(smtp.getServer().getPortAllocated(), "concurrent-" + index)));
				// Both requests reuse the same Mailer profile, with up to two connections and no prewarming.
				arguments.set(arguments.indexOf("--mailer:withConnectionPoolCoreSize") + 1, "0");
				arguments.set(arguments.indexOf("--mailer:withConnectionPoolMaxSize") + 1, "2");
				sends.add(clients.submit(() -> invoke(true, arguments.toArray(new String[0]))));
			}
			assertThat(bothSending.await(20, TimeUnit.SECONDS)).as("Two daemon requests must submit recipients concurrently").isTrue();
			assertThat(sends).allSatisfy(send -> assertThat(send.isDone()).isFalse());
			releaseSends.countDown();
			for (Future<Invocation> send : sends) {
				final Invocation result = send.get(15, TimeUnit.SECONDS);
				assertThat(result.exitCode).as(result.output).isZero();
				assertThat(result.output).doesNotContain("MailSubmissionReceipt");
			}
			assertThat(smtp.getMessages()).hasSize(2);
			final Invocation status = invoke(true, "daemon", "status", "--daemon-instance=smtp-pool");
			assertThat(status.exitCode).as(status.output).isZero();
			assertThat(status.output).contains("mailers=1");
		} finally {
			releaseSends.countDown();
			clients.shutdownNow();
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				invoke(true, "daemon", "stop", "--daemon-instance=smtp-pool");
			}
			smtp.stop();
		}
	}

	@Test
	void omittedAndExplicitlyEmptyHeaderValuesProduceEmptyFieldsInOneShotAndRequiredDaemonSends() throws Exception {
		final Wiser smtp = Wiser.accepter((sender, recipient) -> true).server(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		Invocation start = null;
		try {
			start = invoke(true, "daemon", "start", "--daemon-instance=empty-headers");
			assertThat(start.exitCode).as(start.output).isZero();
			final List<String> arguments = new ArrayList<>(List.of(
					"send", "--daemon=require", "--daemon-instance=empty-headers", "--email:startingBlank",
					"--email:from", "sender@example.test", "--email:to", "receiver@example.test",
					"--email:withHeader", "X-Example",
					"--email:withHeader", "X-Explicit-Empty", "", "--email:withPlainText", "body",
					"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtp.getServer().getPortAllocated()),
					"--mailer:withConnectionPoolCoreSize", "0",
					"--mailer:withProperty", "mail.host", "localhost"
			));
			final List<String> daemonArguments = new ArrayList<>(arguments);
			daemonArguments.addAll(List.of("--mailer:withSmtpClientHostname", "localhost"));
			final Invocation daemon = invoke(true, daemonArguments.toArray(String[]::new));
			assertThat(daemon.exitCode).as(daemon.output).isZero();
			arguments.set(1, "--daemon=off");
			arguments.addAll(List.of("--mailer:withProperty", "mail.smtp.localhost", "localhost"));
			final List<String> oneShotCommand = command(true, arguments.toArray(String[]::new));
			oneShotCommand.add(1, "-ea");
			final Invocation oneShot = invoke(oneShotCommand);
			assertThat(oneShot.exitCode).as(oneShot.output).isZero();
			assertThat(smtp.getMessages()).hasSize(2).allSatisfy(received -> {
				assertThat(received.getMimeMessage().getHeader("X-Example")).containsExactly("");
				assertThat(received.getMimeMessage().getHeader("X-Explicit-Empty")).containsExactly("");
			});
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				invoke(true, "daemon", "stop", "--daemon-instance=empty-headers");
			}
			smtp.stop();
		}
	}

	@Test
	void helpLikeValuesKeepOneShotAndRequiredDaemonSendsComplete() throws Exception {
		final Wiser smtp = Wiser.accepter((sender, recipient) -> true).server(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		Invocation start = null;
		try {
			final String[] arguments = {
					"send", "--daemon=require", "--daemon-instance=help-values", "--email:startingBlank",
					"--email:from", "sender@example.test", "--email:to", "receiver@example.test",
					"--email:withSubject", "How to use --help", "--email:withPlainText", "Here are the instructions.",
					"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtp.getServer().getPortAllocated()),
					"--mailer:withConnectionPoolCoreSize", "0",
					"--mailer:withSmtpClientHostname", "localhost",
					"--mailer:withProperty", "mail.host", "localhost"
			};
			final Invocation absent = invoke(true, arguments);
			assertThat(absent.exitCode).as(absent.output).isEqualTo(CliExitCode.DAEMON_ABSENT.code());
			assertThat(smtp.getMessages()).isEmpty();

			start = invoke(true, "daemon", "start", "--daemon-instance=help-values");
			assertThat(start.exitCode).as(start.output).isZero();
			final Invocation routed = invoke(true, arguments);
			assertThat(routed.exitCode).as(routed.output).isZero();
			arguments[9] = "--email:notAnOption--help";
			final Invocation lookalike = invoke(true, arguments);
			assertThat(lookalike.exitCode).as(lookalike.output).isZero();
			arguments[1] = "--daemon=off";
			arguments[9] = "One-shot --help";
			final Invocation oneShot = invoke(true, arguments);
			assertThat(oneShot.exitCode).as(oneShot.output).isZero();
			assertThat(smtp.getMessages()).hasSize(3);
			final List<String> subjects = new ArrayList<>();
			for (var message : smtp.getMessages()) {
				subjects.add(message.getMimeMessage().getSubject());
				assertThat(message.getMimeMessage().getContent().toString().stripTrailing()).isEqualTo("Here are the instructions.");
			}
			assertThat(subjects).containsExactly("How to use --help", "--email:notAnOption--help", "One-shot --help");
			final Invocation status = invoke(true, "daemon", "status", "--daemon-instance=help-values");
			assertThat(status.exitCode).as(status.output).isZero();
			assertThat(status.output).contains("mailers=1");
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=help-values");
				assertThat(stop.exitCode).as(stop.output).isZero();
			}
			smtp.stop();
		}
	}

	@Test
	void daemonSelectorSpellingsRemainLiteralInOneShotAndDaemonMessages() throws Exception {
		final Wiser smtp = Wiser.accepter((sender, recipient) -> true).server(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		Invocation start = null;
		try {
			start = invoke(true, "daemon", "start", "--daemon-instance=selector-values");
			assertThat(start.exitCode).as(start.output).isZero();
			int received = 0;
			// Message-ID generation needs no machine-host reverse lookup in these payload checks.
			for (String mode : List.of("--daemon=off", "--daemon=require")) {
				final List<String> values = new ArrayList<>(List.of("--daemon=require", "--daemon-instance=../literal", "-d"));
				if ("--daemon=require".equals(mode)) {
					values.add(0, "--daemon=off disables persistence");
				}
				for (String value : values) {
					final Invocation result = invoke(true, "send", mode, "--daemon-instance=selector-values",
							"--email:startingBlank", "--email:from", "sender@example.test", "--email:to", "receiver@example.test",
							"--email:withSubject", value, "--email:withPlainText", value,
							"--email:withHeader", "X-Example", value, "--email:withHeader", "X-Example", "retained",
							"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtp.getServer().getPortAllocated()),
							"--mailer:withProperty", "mail.host", "localhost",
							"--mailer:withSmtpClientHostname", "localhost",
							"--mailer:withConnectionPoolCoreSize", "0");
					assertThat(result.exitCode).as(result.output).isZero();
					assertThat(smtp.getMessages()).hasSize(++received);
					final var message = smtp.getMessages().get(received - 1).getMimeMessage();
					assertThat(message.getSubject()).isEqualTo(value);
					assertThat(message.getContent().toString().stripTrailing()).isEqualTo(value);
					assertThat(message.getHeader("X-Example")).containsExactly(value, "retained");
				}
			}
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=selector-values");
				assertThat(stop.exitCode).as(stop.output).isZero();
			}
			smtp.stop();
		}
	}

	@Test
	void retiredOptionSpellingsRemainLiteralInOneShotAndDaemonMessages() throws Exception {
		final Wiser smtp = Wiser.accepter((sender, recipient) -> true).server(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		Invocation start = null;
		try {
			start = invoke(true, "daemon", "start", "--daemon-instance=retired-values");
			assertThat(start.exitCode).as(start.output).isZero();
			int received = 0;
			// Message-ID generation needs no machine-host reverse lookup in these payload checks.
			// Exercise the help-shaped value in both modes and deliver the bare and assigned forms once.
			for (String mode : List.of("--daemon=off", "--daemon=require")) {
				final List<String> values = "--daemon=off".equals(mode)
						? List.of("--mailer:async", "--mailer:async--help") : List.of("--mailer:async=false", "--mailer:async--help");
				for (String value : values) {
					final Invocation result = invoke(true, "send", mode, "--daemon-instance=retired-values",
							"--email:startingBlank", "--email:from", "sender@example.test", "--email:to", "receiver@example.test",
							"--email:withSubject", value, "--email:withPlainText", value,
							"--email:withHeader", "X-Example", value, "--email:withHeader", "X-Example", "retained",
							"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtp.getServer().getPortAllocated()),
							"--mailer:withProperty", "mail.host", "localhost",
							"--mailer:withSmtpClientHostname", "localhost",
							"--mailer:withConnectionPoolCoreSize", "0");
					assertThat(result.exitCode).as(result.output).isZero();
					assertThat(smtp.getMessages()).hasSize(++received);
					final var message = smtp.getMessages().get(received - 1).getMimeMessage();
					assertThat(message.getSubject()).isEqualTo(value);
					assertThat(message.getContent().toString().stripTrailing()).isEqualTo(value);
					assertThat(message.getHeader("X-Example")).containsExactly(value, "retained");
				}
			}
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=retired-values");
				assertThat(stop.exitCode).as(stop.output).isZero();
			}
			smtp.stop();
		}
	}

	@Test
	void argumentFilesExpandOnceInTheCallerDirectoryForOneShotAndDaemonSends() throws Exception {
		final Path callerDirectory = Files.createDirectory(stateRoot.resolve("caller"));
		final Path daemonDirectory = Files.createDirectory(stateRoot.resolve("daemon"));
		Files.writeString(callerDirectory.resolve("request.args"), "@nested.args\n--email:withPlainText 'Quoted caller body'\n"
				+ "--email:withHeader X-Literal @@literal.txt\n--email:withHeader X-Missing @caller-missing.txt\n"
				+ "--email:withHeader X-Triple @@@literal.txt\n");
		Files.writeString(callerDirectory.resolve("nested.args"), "--email:withSubject @@literal.txt\n");
		Files.writeString(callerDirectory.resolve("simple-request.args"), String.join("\n", "@simple-nested.args",
				"--email:withPlainText", "Simplified caller body", "--email:withHeader", "X-Literal", "@@literal.txt",
				"--email:withHeader", "X-Missing", "@caller-missing.txt", "--email:withHeader", "X-Triple", "@@@literal.txt"));
		Files.writeString(callerDirectory.resolve("simple-nested.args"), "--email:withSubject\n@@literal.txt\n");
		Files.writeString(callerDirectory.resolve("literal.txt"), "wrong-caller-expansion");
		Files.writeString(daemonDirectory.resolve("literal.txt"), "wrong-daemon-expansion");
		Files.writeString(daemonDirectory.resolve("caller-missing.txt"), "wrong-daemon-missing-expansion");
		Files.writeString(daemonDirectory.resolve("request.args"), "--email:withSubject wrong-daemon-request\n");
		final Wiser smtp = Wiser.accepter((sender, recipient) -> true).server(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		Invocation start = null;
		try {
			start = invokeFrom(daemonDirectory, true, "daemon", "start", "--daemon-instance=argument-files");
			assertThat(start.exitCode).as(start.output).isZero();
			int received = 0;
			for (String route : List.of("one-shot", "daemon", "simplified-daemon")) {
				final boolean simplified = route.equals("simplified-daemon");
				final String mode = route.equals("one-shot") ? "--daemon=off" : "--daemon=require";
				final List<String> requestCommand = command(true, new String[] {"send", mode, "--daemon-instance=argument-files",
						"--email:startingBlank", "--email:from", "sender@example.test", "--email:to", "receiver@example.test",
						simplified ? "@simple-request.args" : "@request.args", "--mailer:withSMTPServer", "127.0.0.1",
						Integer.toString(smtp.getServer().getPortAllocated()), "--mailer:withSmtpClientHostname", "localhost",
						"--mailer:withConnectionPoolCoreSize", "0", "--mailer:withProperty", "mail.host", "localhost"});
				if (simplified) {
					requestCommand.add(1, "-Dpicocli.useSimplifiedAtFiles=true");
				}
				final Invocation result = invoke(requestCommand, callerDirectory);
				assertThat(result.exitCode).as(result.output).isZero();
				assertThat(smtp.getMessages()).hasSize(++received);
				final var message = smtp.getMessages().get(received - 1).getMimeMessage();
				assertThat(message.getSubject()).isEqualTo("@literal.txt");
				assertThat(message.getContent().toString().stripTrailing())
						.isEqualTo(simplified ? "Simplified caller body" : "Quoted caller body");
				assertThat(message.getHeader("X-Literal")).containsExactly("@literal.txt");
				assertThat(message.getHeader("X-Missing")).containsExactly("@caller-missing.txt");
				assertThat(message.getHeader("X-Triple")).containsExactly("@@literal.txt");
			}
		} finally {
			if (start != null && start.exitCode == CliExitCode.SUCCESS.code()) {
				final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=argument-files");
				assertThat(stop.exitCode).as(stop.output).isZero();
			}
			smtp.stop();
		}
	}

	@Test
	void daemonAndMailerReuseRemainAvailableWithoutTheOptionalBatchStack() throws Exception {
		final String classPath = withoutBatchStack(System.getProperty("java.class.path"));
		assertThat(classPath).doesNotContain("batch-module", "smtp-connection-pool", "clustered-object-pool");
		final Invocation start = invoke(command(true,
				new String[] { "daemon", "start", "--daemon-instance=no-batch" }, classPath));
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final String[] profile = withLoggingOnlyMode(validationArguments("localhost", "no-batch"));
			final Invocation first = invoke(command(true, profile, classPath));
			final Invocation second = invoke(command(true, profile, classPath));
			assertThat(first.exitCode).as(first.output).isZero();
			assertThat(second.exitCode).as(second.output).isZero();
			assertDaemonMailerCount("no-batch", 0, classPath);

			final Invocation send = invoke(command(true, asSendCommand(profile), classPath));
			assertThat(send.exitCode).as(send.output).isZero();
			assertDaemonMailerCount("no-batch", 1, classPath);
			final Invocation readyFirst = invoke(command(true, profile, classPath));
			final Invocation readySecond = invoke(command(true, profile, classPath));
			final Invocation reusedSend = invoke(command(true, asSendCommand(profile), classPath));
			assertThat(readyFirst.exitCode).as(readyFirst.output).isZero();
			assertThat(readySecond.exitCode).as(readySecond.output).isZero();
			assertThat(reusedSend.exitCode).as(reusedSend.output).isZero();
			assertDaemonMailerCount("no-batch", 1, classPath);
		} finally {
			final Invocation stop = invoke(command(true,
					new String[] { "daemon", "stop", "--daemon-instance=no-batch" }, classPath));
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	@Test
	void concurrentStartsConvergeOnOneReadyDaemon() throws Exception {
		final ExecutorService executor = Executors.newFixedThreadPool(2);
		final CountDownLatch startTogether = new CountDownLatch(1);
		try {
			final List<Future<Invocation>> starts = new ArrayList<>();
			for (int i = 0; i < 2; i++) {
				starts.add(executor.submit(() -> {
					startTogether.await();
					return invoke(true, "daemon", "start", "--daemon-instance=concurrent-start");
				}));
			}
			startTogether.countDown();
			for (Future<Invocation> start : starts) {
				final Invocation result = start.get(30, TimeUnit.SECONDS);
				assertThat(result.exitCode).as(result.output).isZero();
			}
			final Invocation status = invoke(true, "daemon", "status", "--daemon-instance=concurrent-start");
			assertThat(status.exitCode).as(status.output).isZero();
			assertThat(status.output).contains("state=READY");
		} finally {
			startTogether.countDown();
			executor.shutdownNow();
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=concurrent-start");
			assertThat(stop.exitCode).as(stop.output).isIn(CliExitCode.SUCCESS.code(), CliExitCode.DAEMON_ABSENT.code());
		}
	}

	@Test
	void authenticatedRestartReplacesTheDaemonGeneration() throws Exception {
		final Invocation start = invoke(true, "daemon", "start", "--daemon-instance=restart");
		assertThat(start.exitCode).as(start.output).isZero();
		try {
			final Invocation before = invoke(true, "daemon", "status", "--daemon-instance=restart");
			final Invocation restart = invoke(true, "daemon", "restart", "--daemon-instance=restart");
			final Invocation after = invoke(true, "daemon", "status", "--daemon-instance=restart");
			assertThat(before.exitCode).as(before.output).isZero();
			assertThat(restart.exitCode).as(restart.output).isZero();
			assertThat(after.exitCode).as(after.output).isZero();
			assertThat(after.output).contains("state=READY", "mailers=0");
			assertThat(value(before.output, "pid")).isNotEqualTo(value(after.output, "pid"));
		} finally {
			final Invocation stop = invoke(true, "daemon", "stop", "--daemon-instance=restart");
			assertThat(stop.exitCode).as(stop.output).isZero();
		}
	}

	private String[] validationArguments(final String smtpHost) {
		return validationArguments(smtpHost, "integration");
	}

	private String[] validationArguments(final String smtpHost, final String instance) {
		return new String[] {
				"validate", "--daemon=require", "--daemon-instance=" + instance,
				"--email:startingBlank",
				"--email:from", "sender@example.com",
				"--email:withSubject", "Daemon validation",
				"--email:withPlainText", "Body",
				"--email:to", "Recipient", "recipient@example.com",
				"--mailer:withSMTPServer", smtpHost, "25",
				"--mailer:withProperty", "mail.host", "localhost"
		};
	}

	private static String[] withLoggingOnlyMode(final String[] arguments) {
		final String[] loggingOnlyArguments = Arrays.copyOf(arguments, arguments.length + 2);
		loggingOnlyArguments[arguments.length] = "--mailer:withTransportModeLoggingOnly";
		loggingOnlyArguments[arguments.length + 1] = "true";
		return loggingOnlyArguments;
	}

	private static String[] asSendCommand(final String[] validationArguments) {
		final String[] sendArguments = validationArguments.clone();
		sendArguments[0] = "send";
		return sendArguments;
	}

	private void assertDaemonMailerCount(final String instance, final int count) throws Exception {
		assertDaemonMailerCount(instance, count, System.getProperty("java.class.path"));
	}

	private void assertDaemonMailerCount(final String instance, final int count, final String classPath) throws Exception {
		final Invocation status = invoke(command(true,
				new String[] { "daemon", "status", "--daemon-instance=" + instance }, classPath));
		assertThat(status.exitCode).as(status.output).isZero();
		assertReadyMailerCount(status.output, count);
	}

	private static void assertDaemonMailerCount(final DaemonClient client, final int count) {
		final CliExecutionResult status = client.status();
		assertThat(status.category()).as(status.stderr()).isEqualTo(CliExitCode.SUCCESS);
		assertReadyMailerCount(status.stdout(), count);
	}

	private static void assertReadyMailerCount(final String output, final int count) {
		assertThat(output).contains("state=READY", "transport=TCP", "activeMailerLeases=0", "mailerCloseFailures=0");
		assertThat(value(output, "mailers")).as(output).isEqualTo(Integer.toString(count));
	}

	private DaemonClient statusClient(final String instance) {
		final String previous = System.getProperty(DaemonPaths.STATE_DIRECTORY_PROPERTY);
		try {
			System.setProperty(DaemonPaths.STATE_DIRECTORY_PROPERTY, stateRoot.toString());
			return new DaemonClient(instance);
		} finally {
			if (previous == null) {
				System.clearProperty(DaemonPaths.STATE_DIRECTORY_PROPERTY);
			} else {
				System.setProperty(DaemonPaths.STATE_DIRECTORY_PROPERTY, previous);
			}
		}
	}

	private static void assertThinClassLoading(final Invocation invocation) {
		assertThat(invocation.output)
				.doesNotContain("org.simplejavamail.internal.clisupport.CliSupport source:")
				.doesNotContain("org.simplejavamail.config.ConfigLoader source:")
				.doesNotContain("org.simplejavamail.api.mailer.Mailer source:")
				.doesNotContain("jakarta.mail.Session source:");
	}

	private String[] secretValidationArguments(final String password, final String body) {
		return new String[] {
				"validate", "--daemon=require", "--daemon-instance=integration",
				"--email:startingBlank",
				"--email:from", "sender@example.com",
				"--email:withSubject", "Secret scan",
				"--email:withPlainText", body,
				"--email:to", "Recipient", "recipient@example.com",
				"--mailer:withSMTPServer", "localhost", "25", "user", password,
				"--mailer:withProperty", "mail.host", "localhost"
		};
	}

	private String[] sendArguments(final int smtpPort, final String subject) {
		// Message-ID and SMTP greeting hostnames are separate fixture inputs; neither needs machine DNS.
		return new String[] {
				"send", "--daemon=require", "--daemon-instance=smtp-pool",
				"--email:startingBlank",
				"--email:from", "sender@example.com",
				"--email:withSubject", subject,
				"--email:withPlainText", "Daemon SMTP pool reuse",
				"--email:to", "Recipient", "recipient@example.com",
				"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtpPort),
				"--mailer:withConnectionPoolCoreSize", "1",
				"--mailer:withConnectionPoolMaxSize", "1",
				"--mailer:withConnectionPoolExpireAfterMillis", "60000",
				"--mailer:withSessionTimeout", "30000", "--mailer:withConnectTimeout", "10000", "--mailer:withReadTimeout", "45000",
				"--mailer:withSmtpClientHostname", "localhost",
				"--mailer:withProperty", "mail.host", "localhost"
		};
	}

	private String[] connectArguments(final int smtpPort) {
		return new String[] {
				"connect", "--daemon=require", "--daemon-instance=smtp-pool",
				"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtpPort),
				"--mailer:withConnectionPoolCoreSize", "1",
				"--mailer:withConnectionPoolMaxSize", "1",
				"--mailer:withConnectionPoolExpireAfterMillis", "60000",
				"--mailer:withSessionTimeout", "30000", "--mailer:withConnectTimeout", "10000", "--mailer:withReadTimeout", "45000",
				"--mailer:withSmtpClientHostname", "localhost",
				"--mailer:withProperty", "mail.host", "localhost"
		};
	}

	private Invocation invoke(final boolean forceTcp, final String... arguments) throws Exception {
		return invoke(command(forceTcp, arguments));
	}

	private Invocation invoke(final List<String> command) throws Exception {
		return invoke(command, null);
	}

	private Invocation invokeFrom(final Path workingDirectory, final boolean forceTcp, final String... arguments) throws Exception {
		return invoke(command(forceTcp, arguments), workingDirectory);
	}

	private Invocation invoke(final List<String> command, final Path workingDirectory) throws Exception {
		final Path output = Files.createTempFile(stateRoot, "cli-", ".log");
		final ProcessBuilder processBuilder = new ProcessBuilder(command)
				.redirectErrorStream(true)
				.redirectOutput(output.toFile());
		if (workingDirectory != null) {
			processBuilder.directory(workingDirectory.toFile());
		}
		final Process process = processBuilder.start();
		final boolean exited = process.waitFor(30, TimeUnit.SECONDS);
		if (!exited) {
			process.destroyForcibly();
			process.waitFor(5, TimeUnit.SECONDS);
		}
		final String text = Files.readString(output, StandardCharsets.UTF_8);
		assertThat(exited).as(text).isTrue();
		return new Invocation(process.exitValue(), text);
	}

	private List<String> command(final boolean forceTcp, final String[] arguments) {
		return command(forceTcp, arguments, System.getProperty("java.class.path"));
	}

	private List<String> command(final boolean forceTcp, final String[] arguments, final String classPath) {
		final List<String> command = new ArrayList<>();
		command.add(javaExecutable());
		command.add("-D" + DaemonPaths.STATE_DIRECTORY_PROPERTY + "=" + stateRoot);
		if (forceTcp) {
			command.add("-D" + DaemonPaths.FORCE_TCP_PROPERTY + "=true");
		}
		command.add("-Dsimplejavamail.cli.daemon.console-child=true");
		command.add("-cp");
		command.add(classPath);
		command.add("org.simplejavamail.cli.SimpleJavaMail");
		command.addAll(List.of(arguments));
		return command;
	}

	private static String withoutBatchStack(final String classPath) {
		return Arrays.stream(classPath.split(java.util.regex.Pattern.quote(File.pathSeparator)))
				.filter(entry -> {
					final String normalized = entry.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
					return !normalized.contains("/batch-module/")
							&& !normalized.contains("/smtp-connection-pool/")
							&& !normalized.contains("/clustered-object-pool/")
							&& !normalized.contains("/generic-object-pool/");
				})
				.collect(java.util.stream.Collectors.joining(File.pathSeparator));
	}

	private static String value(final String status, final String key) {
		return status.lines()
				.filter(line -> line.startsWith(key + "="))
				.map(line -> line.substring(key.length() + 1))
				.findFirst()
				.orElseThrow();
	}

	private static String javaExecutable() {
		return Path.of(System.getProperty("java.home"), "bin", DaemonPaths.isWindows() ? "java.exe" : "java").toString();
	}

	private record Invocation(int exitCode, String output) {
	}
}
