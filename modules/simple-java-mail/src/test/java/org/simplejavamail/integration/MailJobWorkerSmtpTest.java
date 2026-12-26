package org.simplejavamail.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailRecipientResult;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.subethamail.wiser.WiserMessage;
import testutil.smtp.ScriptedSmtpServer;
import testutil.smtp.RecordingSmtpServer;
import testutil.testrules.SmtpServerExtension;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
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
	void onePreparerWorksWithAReservationAndAnOpenConnection() throws Exception {
		final var preparer = MAIL.integration().preparer((String id) -> queuedInvoice(id, false));
		try (Mailer mailer = smtpMailer(smtpServer.getPort())) {
			try (var place = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
				assertThat(place.sendMail(preparer.prepare("first")).getCompletion().get(10, TimeUnit.SECONDS).getStatus())
						.isEqualTo(MailSubmissionStatus.ACCEPTED);
			}
			mailer.withOpenConnection(sender -> sender.sendMail(preparer.prepare("second")));
		}
		assertThat(smtpServer.getMessages()).extracting(message -> message.getMimeMessage().getSubject()).containsExactly("first", "second");
	}

	@Test
	void customMailerCanInspectTheMandatoryRequestOnExactAndCopiedMail() throws Exception {
		final SimpleJavaMail required = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE,
				"simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load());
		final List<Boolean> requirements = new ArrayList<>();
		final CustomMailer handoff = new CustomMailer() {
			@Override public void testConnection(final OperationalConfig config, final Session session) { }

			@Override
			public void sendMessage(final OperationalConfig config, final Session session, final Email email, final MimeMessage message) {
				assertThat(email.getDeliveryStatusNotification()).isNotNull();
				final SmtpDeliveryEnvelope envelope = MAIL.integration().resolveDeliveryEnvelope(email, message);
				assertThat(envelope.getRecipients()).extracting(recipient -> recipient.getAddress()).containsExactly(BUYER, ARCHIVE);
				assertThat(envelope.isDeliveryStatusNotificationRequired()).isEqualTo(email.isDeliveryStatusNotificationRequired());
				requirements.add(email.isDeliveryStatusNotificationRequired());
			}
		};
		try (Mailer approving = required.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
		     Mailer worker = MAIL.mailerBuilder().withCustomMailer(handoff).buildMailer()) {
			final Email frozen = MAIL.integration().finalizeForQueue(approving, queuedInvoice("Stored invoice", false));
			final var copy = MAIL.emailBuilder().copying(frozen);
			final Email edited = copy.withSubject("A fresh copy").buildEmail();
			assertThat(edited.getDeliveryEnvelope()).isNull();
			final Email optional = copy.useConfiguredSmtpDeliveryOptions()
					.withSmtpDeliveryOptions(frozen.getDeliveryEnvelope().getSmtpDeliveryOptions()).buildEmail();
			for (Email invoice : List.of(frozen, edited, optional)) {
				worker.sync().sendMail(invoice);
			}
			assertThat(requirements).containsExactly(true, true, false);
		}
	}

	@Test
	void copyingAnApprovedEmailRetainsItsMandatoryDsnUntilTheRequestIsCleared() throws Exception {
		final SimpleJavaMail required = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load());
		try (Mailer approving = required.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
		     RecordingSmtpServer relay = new RecordingSmtpServer(); Mailer worker = smtpMailer(relay.port())) {
			final Email frozen = MAIL.integration().finalizeForQueue(approving, queuedInvoice("Stored invoice", false));
			final var draft = MAIL.emailBuilder().copying(frozen);
			final Email edited = draft.withSubject("A fresh copy").buildEmail();
			final var send = worker.async().sendMail(edited).getOutcome().get(6, TimeUnit.SECONDS);
			assertThat(send.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
			assertThat(relay.commands()).noneMatch(command -> command.startsWith("MAIL FROM:"));
			final Email cleared = draft.useConfiguredSmtpDeliveryOptions().buildEmail();
			assertThat(worker.rehearse(cleared).getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isFalse();
			assertThat(approving.rehearse(cleared).getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isTrue();
			assertThat(worker.sync().sendMail(cleared).isFullyAcceptedForSubmission()).isTrue();
			assertThat(relay.messages()).hasSize(1);
		}
	}

	@Test
	void restoringAnEnvelopeCannotTurnAMandatoryNotificationIntoABestEffortRequest() throws Exception {
		final SimpleJavaMail required = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load());
		final Email frozen;
		try (Mailer approving = required.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			frozen = MAIL.integration().finalizeForQueue(approving, queuedInvoice("Stored invoice", false));
		}
		final byte[] eml = MAIL.converter().fromEmail(frozen).toEmlBytes();
		final SmtpDeliveryEnvelope original = frozen.getDeliveryEnvelope();
		assertThat(original.isDeliveryStatusNotificationRequired()).isTrue();
		final SmtpDeliveryEnvelope restored = SmtpDeliveryEnvelope.builder()
				.withRecipients(original.getRecipients())
				.withSmtpDeliveryOptions(original.getSmtpDeliveryOptions())
				.withDeliveryStatusNotificationRequired(original.isDeliveryStatusNotificationRequired())
				.build();
		try (RecordingSmtpServer relay = new RecordingSmtpServer(); Mailer worker = smtpMailer(relay.port())) {
			final var delivery = MAIL.integration().exactEmlWorker(worker, (byte[] bytes) -> bytes, ignored -> restored);
			final MailSubmissionException failed = catchThrowableOfType(() -> delivery.send(eml), MailSubmissionException.class);
			assertThat(failed.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
			assertThat(relay.commands()).noneMatch(command -> command.startsWith("MAIL FROM:"));
			assertThat(relay.messages()).isEmpty();
		}
	}

	@Test
	void anArchiveLockDeliversBothTheComposedAndQueuedMailWithoutABccHeader() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder()
				.withMap(Map.of("simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email draft = queuedInvoice("Archive test", false);
		try (Mailer mailer = company.mailerBuilder().withSMTPServer("localhost", smtpServer.getPort())
				.withTransportStrategy(TransportStrategy.SMTP)
				.withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
				.buildMailer()) {
			final Email ready = company.integration().finalizeForQueue(mailer, draft);
			assertThat(mailer.sync().sendMail(draft).getAcceptedRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(mailer.sync().sendMail(ready).getAcceptedRecipients()).containsExactly(BUYER, ARCHIVE);
		}
		assertThat(smtpServer.getMessages()).extracting(WiserMessage::getEnvelopeReceiver)
				.containsExactly(BUYER, ARCHIVE, BUYER, ARCHIVE);
		assertThat(smtpServer.getMessages()).allSatisfy(message -> assertThat(message.getMimeMessage().getHeader("Bcc")).isNull());
	}

	@Test
	void theArchiveAndBothEnvelopeRecipientsReceiveTheSameFinalizedContent() throws Exception {
		final byte[] archive;
		try (Mailer mailer = smtpMailer(smtpServer.getPort())) {
			final Email draft = MAIL.emailBuilder().copying(queuedInvoice("Final invoice", false))
					.withBounceTo(REPLY_ADDRESS)
					.withOverrideReceivers(MAIL.recipientBuilder().to(BUYER), MAIL.recipientBuilder().to(ARCHIVE))
					.buildEmail();
			final Email frozen = MAIL.integration().finalizeForQueue(mailer, draft);
			archive = MAIL.converter().fromEmail(frozen).toEmlBytes();
			assertThat(MAIL.integration().worker(mailer).send(frozen).getAcceptedRecipients()).containsExactly(BUYER, ARCHIVE);
		}
		assertThat(smtpServer.getMessages()).extracting(WiserMessage::getEnvelopeReceiver).containsExactly(BUYER, ARCHIVE);
		assertThat(smtpServer.getMessages()).allSatisfy(message -> {
			assertThat(message.getData()).isEqualTo(archive);
			assertThat(message.getEnvelopeSender()).isEqualTo(REPLY_ADDRESS);
			assertThat(message.getMimeMessage().getAllRecipients()).extracting(Object::toString).containsExactly(BUYER);
		});
	}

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
