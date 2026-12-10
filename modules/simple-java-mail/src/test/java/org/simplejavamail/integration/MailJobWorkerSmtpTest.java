package org.simplejavamail.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.MailRecipientResult;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.subethamail.wiser.WiserMessage;
import testutil.smtp.ScriptedSmtpServer;
import testutil.testrules.SmtpServerExtension;

import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static java.util.stream.Collectors.toList;

@Timeout(45)
class MailJobWorkerSmtpTest {

	private static final String BUYER = "buyer@example.test";
	private static final String ARCHIVE = "archive@example.test";
	private static final String REPLY_ADDRESS = "billing@example.test";
	private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

	@RegisterExtension
	final SmtpServerExtension smtpServer = new SmtpServerExtension(0, null, null, false);

	@Test
	void submitsFinalizedSignedBytesToBothVisibleAndHiddenEnvelopeRecipients() throws Exception {
		final String visibleRecipient = "receiver@example.com";
		final byte[] signedInvoice;
		try (InputStream source = getClass().getResourceAsStream("/openpgpjs/signed-mixed.eml")) {
			signedInvoice = source.readAllBytes();
		}
		try (Mailer mailer = smtpMailer(smtpServer.getPort())) {
			final var worker = MAIL.integration().exactEmlWorker(mailer, (byte[] bytes) -> bytes,
					(bytes, envelope) -> envelope.withEnvelopeSender(REPLY_ADDRESS).withEnvelopeRecipients(visibleRecipient, ARCHIVE));
			assertThat(worker.send(signedInvoice).getAcceptedRecipients()).containsExactly(visibleRecipient, ARCHIVE);
		}
		assertThat(smtpServer.getMessages()).extracting(WiserMessage::getEnvelopeReceiver).containsExactly(visibleRecipient, ARCHIVE);
		assertThat(smtpServer.getMessages()).allSatisfy(message -> {
			assertThat(message.getData()).isEqualTo(signedInvoice);
			assertThat(message.getEnvelopeSender()).isEqualTo(REPLY_ADDRESS);
		});
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void leavesPartialOrUncertainSubmissionEvidenceOnTheSendFailure(final boolean loseFinalReply) throws Exception {
		try (ScriptedSmtpServer relay = new ScriptedSmtpServer(1, peer -> {
			peer.greet("250 localhost");
			peer.expect("MAIL FROM:<" + REPLY_ADDRESS + ">");
			peer.reply("250 sender accepted");
			peer.expect("RCPT TO:<" + BUYER + ">");
			peer.reply("250 accepted");
			peer.expect("RCPT TO:<" + ARCHIVE + ">");
			peer.reply("450 mailbox temporarily unavailable");
			peer.expect("DATA");
			peer.reply("354 send content");
			for (String line = peer.readLine(); !".".equals(line); line = peer.readLine()) {
				assertThat(line).as("SMTP content arrives before the final reply").isNotNull();
			}
			if (!loseFinalReply) {
				peer.reply("250 queued");
				// A failed submission may retire the connection without a graceful SMTP QUIT.
				final String next = peer.readLine();
				if (next != null) {
					assertThat(next).isEqualTo("QUIT");
					peer.reply("221 bye");
					peer.expectClosed();
				}
			}
		}); Mailer mailer = smtpMailer(relay.port())) {
			final var worker = MAIL.integration().worker(mailer, (String subject) -> queuedInvoice(subject, true));
			final MailSubmissionException failure = catchThrowableOfType(() -> worker.send("invoice-42"), MailSubmissionException.class);
			assertThat(failure).isNotNull();
			final var receipt = failure.getSubmissionReceipt().orElseThrow();
			if (loseFinalReply) {
				assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
				assertThat(receipt.getRetryDisposition()).isEqualTo(MailRetryDisposition.DUPLICATE_RISK);
			} else {
				assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.PARTIALLY_ACCEPTED);
				assertThat(receipt.getAcceptedRecipients()).containsExactly(BUYER);
				assertThat(receipt.getRetryableRecipients()).extracting(MailRecipientResult::getEnvelopeAddress).containsExactly(ARCHIVE);
			}
		}
	}

	@Test
	void aSeparateWorkerCanSubmitTheEmailAfterTheProducerProcessExits(@TempDir final Path queue) throws Exception {
		final Path savedJob = queue.resolve("invoice-42.job");
		runProcess("save", savedJob);
		assertThat(savedJob).isRegularFile();
		assertThat(smtpServer.getMessages()).isEmpty();
		runProcess("send", savedJob, Integer.toString(smtpServer.getPort()));
		assertThat(smtpServer.getMessages()).singleElement().satisfies(message -> {
			assertThat(message.getEnvelopeReceiver()).isEqualTo(BUYER);
			assertThat(message.getMimeMessage().getSubject()).isEqualTo("invoice-42");
		});
	}

	private static Mailer smtpMailer(final int port) {
		return MAIL.mailerBuilder().withSMTPServer("localhost", port).withTransportStrategy(TransportStrategy.SMTP)
				.withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
				.buildMailer();
	}

	private static Email queuedInvoice(final String subject, final boolean allowPartial) {
		final String[] recipients = allowPartial ? new String[] {BUYER, ARCHIVE} : new String[] {BUYER};
		return MAIL.emailBuilder().startingBlank().from(REPLY_ADDRESS).withRecipients(Arrays.stream(recipients)
				.map(address -> MAIL.recipientBuilder().withAddress(address).withType(TO).build()).collect(toList()))
				.withSubject(subject).withPlainText("Invoice #42")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(allowPartial).build()).buildEmail();
	}

	private static void runProcess(final String action, final Path savedJob, final String... extraArguments) throws Exception {
		final Path output = savedJob.resolveSibling(action + ".log");
		final Path arguments = savedJob.resolveSibling(action + ".args");
		final String classpath = System.getProperty("java.class.path").replace('\\', '/');
		Files.writeString(arguments, "-cp\n\"" + classpath + "\"\n" + QueueProcess.class.getName() + "\n" + action
				+ "\n\"" + savedJob.toString().replace('\\', '/') + "\"\n" + String.join("\n", extraArguments));
		final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + arguments)
				.redirectErrorStream(true).redirectOutput(output.toFile()).start();
		try {
			assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("%s process completed", action).isTrue();
			assertThat(child.exitValue()).as("%s process output: %s", action, Files.readString(output)).isZero();
		} finally {
			if (child.isAlive()) {
				child.destroyForcibly();
				child.waitFor(5, TimeUnit.SECONDS);
			}
		}
	}

	/** The test's storage format and the process entry points are application code. */
	public static final class QueueProcess {
		public static void main(final String[] args) throws Exception {
			final Path job = Path.of(args[1]);
			if ("save".equals(args[0])) {
				MAIL.integration().producerForVoidSave(email -> save(job, email)).enqueue(queuedInvoice("invoice-42", false));
				return;
			}
			try (ObjectInputStream stored = new ObjectInputStream(Files.newInputStream(job)); Mailer mailer = smtpMailer(Integer.parseInt(args[2]))) {
				final Email email = (Email) stored.readObject();
				assertThat(MAIL.integration().worker(mailer).send(email).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			}
		}

		private static void save(final Path job, final Email email) {
			try (ObjectOutputStream store = new ObjectOutputStream(Files.newOutputStream(job))) {
				store.writeObject(email);
			} catch (final IOException failure) {
				throw new UncheckedIOException(failure);
			}
		}
	}
}
