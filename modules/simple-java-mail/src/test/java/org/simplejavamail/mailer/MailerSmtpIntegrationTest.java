package org.simplejavamail.mailer;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.ParseException;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.CalendarMethod;
import org.simplejavamail.api.email.ContentTransferEncoding;
import org.simplejavamail.api.email.DecryptionStatus;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailAssert;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EncryptionStatus;
import org.simplejavamail.api.email.ProtectionCoverage;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SignatureStatus;
import org.simplejavamail.api.email.SignatureVerification;
import org.simplejavamail.api.email.ValueInspection;
import org.simplejavamail.api.email.config.ContentEncodingConfig;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.OpenPgpReceiveConfig;
import org.simplejavamail.api.email.config.OpenPgpSigningConfig;
import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.EmailTooBigException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.converter.EmailConverter;
import testutil.ConfigLoaderTestHelper;
import testutil.TestMessages;
import testutil.testrules.MimeMessageAndEnvelope;
import testutil.testrules.SmtpServerExtension;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static demo.ResourceFolderHelper.determineResourceFolder;
import static jakarta.mail.Message.RecipientType.TO;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.assertj.core.data.MapEntry.entry;
import static org.simplejavamail.api.email.ContentTransferEncoding.BIT7;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption.HEADERS_ONLY;
import static org.simplejavamail.converter.EmailConverter.mimeMessageToEmail;
import static org.simplejavamail.converter.EmailConverter.mimeMessageToEmailBuilder;
import static org.simplejavamail.internal.util.MiscUtil.normalizeNewlines;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;
import static org.simplejavamail.util.TestDataHelper.loadPkcs12KeyStore;
import static testutil.TestMessages.archivedOutlookMeeting;
import static testutil.testrules.ReceivedMailAssertions.assertEnvelopeMatches;

/** Verifies the SMTP envelope and received MIME on an embedded Wiser server. */
@Timeout(45)
public class MailerSmtpIntegrationTest {

	private static final String RESOURCES = determineResourceFolder("simple-java-mail") + "/test/resources";

	private static final String RESOURCE_TEST_MESSAGES = RESOURCES + "/test-messages";

	private static final String RESOURCES_PKCS = RESOURCES + "/pkcs12";

	private static final String USERNAME = "usey";
	private static final String PASSWORD = "passy";

	@RegisterExtension
	static final SmtpServerExtension smtpServerExtension = new SmtpServerExtension(0, USERNAME, PASSWORD);


	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

	private MailerRegularBuilder<?> smtpMailer() {
		return mail.mailerBuilder()
				.withSMTPServer("localhost", smtpServerExtension.getPort(), USERNAME, PASSWORD)
				.withProperty("mail.host", "localhost")
				.withProperty("mail.smtp.localhost", "localhost");
	}

	private MimeMessageAndEnvelope deliver(final Email email) throws Exception {
		try (Mailer mailer = smtpMailer().buildMailer()) {
			return deliver(mailer, email);
		}
	}

	private MimeMessageAndEnvelope deliver(final Mailer mailer, final Email email) throws MessagingException {
		mailer.sync().sendMail(email);
		return smtpServerExtension.getOnlyMessage();
	}

	@Test
	void redirectsTheEnvelopeWhileKeepingTheVisibleRecipient() throws Exception {
		final Email message = mail.emailBuilder().startingBlank()
				.from("Scheduler", "scheduler@example.test")
				.to("Team", "team@example.test")
				.withOverrideReceivers(mail.recipientBuilder().to("Test inbox", "test-inbox@example.test"))
				.withBounceTo("Delivery errors", "bounces@example.test")
				.withSubject("Review moved to 10:00")
				.withPlainText("Please update your calendar.")
				.buildEmail();

		final MimeMessageAndEnvelope delivery = deliver(message);
		assertThat(delivery.getEnvelopeReceiver()).isEqualTo("test-inbox@example.test");
		assertThat(delivery.getEnvelopeSender()).isEqualTo("bounces@example.test");
		final Email received = mimeMessageToEmail(delivery.getMimeMessage());
		EmailAssert.assertThat(received).hasOnlyRecipients(new Recipient("Team", "team@example.test", TO, null))
				.hasFromRecipient(new Recipient("Scheduler", "scheduler@example.test", null, null));
		assertThat(received.getOverrideReceivers()).isEmpty();
		assertThat(received.getBounceToRecipient()).isNull();
	}

	@Test
	void asyncDeliveryAssignsAnIdAndDateToAPlainStatusUpdate() throws Exception {
		final Email message = TestMessages.releaseStatusUpdate(mail).buildEmail();
		assertThat(message.getId()).isNull();
		assertThat(message.getSentDate()).isNull();
		final Instant started = Instant.now().truncatedTo(ChronoUnit.SECONDS);
		try (Mailer mailer = smtpMailer().buildMailer()) {
			final MailSubmissionReceipt receipt = mailer.async().sendMail(message).getCompletion().get(20, TimeUnit.SECONDS);
			final MimeMessageAndEnvelope delivery = smtpServerExtension.getOnlyMessage();
			assertEnvelopeMatches(delivery, message);
			final Email received = mimeMessageToEmail(delivery.getMimeMessage());
			assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(received.getId()).isNotBlank().isEqualTo(receipt.getEmailId()).isEqualTo(message.getId());
			assertThat(received.getSentDateAsInstant()).isBetween(started, Instant.now());
			EmailAssert.assertThat(received).hasSubject("Build 42 passed").hasPlainText("All release checks passed.\r\n")
					.hasOnlyRecipients(new Recipient("Release team", "releases@example.test", TO, null))
					.hasReplyToRecipients(new Recipient("Build service", "build@example.test", null, null));
			assertThat(delivery.getMimeMessage().getHeader("Reply-To")).isNull();
		}
	}

	@Test
	void multipartCancellationRetainsItsBodyAlternativesAndNamedResources() throws Exception {
		final Email cancellation = TestMessages.meetingCancellation(mail)
				.withReplyTo("Coordinator", "coordinator@example.test").buildEmail();

		final MimeMessageAndEnvelope delivery = deliver(cancellation);
		assertEnvelopeMatches(delivery, cancellation);
		final MimeMessage wire = delivery.getMimeMessage();
		final MimeMultipart mixed = (MimeMultipart) wire.getContent();
		assertThat(wire.isMimeType("multipart/mixed")).isTrue();
		assertThat(mixed.getCount()).isEqualTo(4);
		final MimeMultipart related = (MimeMultipart) mixed.getBodyPart(0).getContent();
		assertThat(mixed.getBodyPart(0).isMimeType("multipart/related")).isTrue();
		assertThat(related.getCount()).isEqualTo(3);
		assertThat(related.getBodyPart(0).isMimeType("multipart/alternative")).isTrue();
		final MimeMultipart alternatives = (MimeMultipart) related.getBodyPart(0).getContent();
		assertThat(alternatives.getCount()).isEqualTo(3);
		assertThat(alternatives.getBodyPart(0).isMimeType("text/plain")).isTrue();
		assertThat(alternatives.getBodyPart(1).isMimeType("text/html")).isTrue();
		final ContentType invitation = new ContentType(alternatives.getBodyPart(2).getContentType());
		assertThat(invitation.getBaseType()).isEqualTo("text/calendar");
		assertThat(invitation.getParameter("method")).isEqualTo("CANCEL");
		assertThat(related.getBodyPart(1).getHeader("Content-ID")).containsExactly("<organizer>");
		assertThat(related.getBodyPart(2).getHeader("Content-ID")).containsExactly("<host>");

		final Email received = mimeMessageToEmail(wire);
		EmailAssert.assertThat(received).hasSubject("Planning cancelled")
				.hasPlainText(TestMessages.CANCELLATION_TEXT).hasHTMLText(TestMessages.CANCELLATION_HTML)
				.hasCalendarMethod(CalendarMethod.CANCEL).hasCalendarText(TestMessages.CANCELLATION_CALENDAR)
				.hasReplyToRecipients(new Recipient("Coordinator", "coordinator@example.test", null, null));
		assertThat(received.getAttachments()).extracting(AttachmentResource::getName)
				.containsExactly("agenda.txt", "venue.txt", "agenda-copy.txt");
		for (AttachmentResource attachment : received.getAttachments()) {
			assertAttachmentMetadata(attachment, "text/plain", attachment.getName());
			assertThat(attachment.getContentTransferEncoding()).isEqualTo(BIT7);
		}
		final byte[] agenda = "Budget review\r\nNext release".getBytes(UTF_8);
		assertThat(received.getAttachments().get(0).readAllBytes()).containsExactly(agenda);
		assertThat(received.getAttachments().get(1).readAllData(UTF_8)).isEqualTo("Room 2");
		assertThat(received.getAttachments().get(2).readAllBytes()).containsExactly(agenda);
		assertThat(received.getEmbeddedImages()).extracting(AttachmentResource::getName)
				.containsExactlyInAnyOrder("organizer", "host");
		for (AttachmentResource image : received.getEmbeddedImages()) {
			assertAttachmentMetadata(image, "image/png", image.getName());
			assertThat(image.getContentTransferEncoding()).isEqualTo(ContentTransferEncoding.BASE_64);
			assertThat(image.readAllBytes()).containsExactly(TestMessages.meetingBadge());
		}
	}

	@Test
	void sendsRepeatedHeadersAndReceiptDestinationsAlongsideMailerTemplates() throws Exception {
		final Email defaults = mail.emailBuilder().startingBlank()
				.withHeader("X-Team", "Operations").withHeader("X-Priority-Label", "routine").buildEmail();
		final Email overrides = mail.emailBuilder().startingBlank()
				.withHeader("X-Priority-Label", "urgent").withHeader("X-Channel", "on-call").buildEmail();
		final Email notice = mail.emailBuilder().startingBlank()
				.from("alerts@example.test").to("operator@example.test").withSubject("Incident assigned")
				.withPlainText("Please acknowledge incident 42.")
				.withHeader("X-Incident", "42").withHeader("X-Tag", "database").withHeader("X-Tag", "storage")
				.withHeader("X-Channel", "requested")
				.withDispositionNotificationTo("read@example.test")
				.withReturnReceiptTo("Receipt desk", "receipts@example.test").buildEmail();
		try (Mailer governed = smtpMailer().withEmailDefaults(defaults).withEmailOverrides(overrides).buildMailer()) {
			final MimeMessageAndEnvelope delivery = deliver(governed, notice);
			assertEnvelopeMatches(delivery, notice);
			final MimeMessage wire = delivery.getMimeMessage();
			assertThat(wire.getHeader("X-Tag")).containsExactly("database", "storage");
			assertThat(wire.getHeader("X-Incident")).containsExactly("42");
			assertThat(wire.getHeader("X-Team")).containsExactly("Operations");
			assertThat(wire.getHeader("X-Priority-Label")).containsExactly("urgent");
			assertThat(wire.getHeader("X-Channel")).containsExactly("on-call");
			final Email received = mimeMessageToEmail(wire);
			assertThat(received.getHeaders().get("X-Tag")).containsExactly("database", "storage");
			EmailAssert.assertThat(received).hasUseDispositionNotificationTo(true).hasUseReturnReceiptTo(true)
					.hasDispositionNotificationTo(new Recipient(null, "read@example.test", null, null))
					.hasReturnReceiptTo(new Recipient("Receipt desk", "receipts@example.test", null, null));
		}
	}

	@Test
	void deliversTheSuppliedMessageIdAndSentDate() throws Exception {
		final Instant issued = Instant.parse("2025-03-17T09:30:00Z");
		final Email statement = mail.emailBuilder().startingBlank()
				.from("billing@example.test").to("customer@example.test")
				.withSubject("March statement").withPlainText("Your March statement is ready.")
				.fixingMessageId("<march-statement@example.test>").fixingSentDate(Date.from(issued)).buildEmail();

		final MimeMessageAndEnvelope delivery = deliver(statement);
		assertEnvelopeMatches(delivery, statement);
		final MimeMessage wire = delivery.getMimeMessage();
		assertThat(wire.getMessageID()).isEqualTo("<march-statement@example.test>");
		assertThat(wire.getSentDate().toInstant()).isEqualTo(issued);
		final Email received = mimeMessageToEmail(wire);
		assertThat(received.getId()).isEqualTo("<march-statement@example.test>");
		assertThat(received.getSentDateAsInstant()).isEqualTo(issued);
	}

	@Test
	public void protectedOpenPgpSurvivesAngusEightBitMimeTransport() throws Exception {
		final byte[] publicKey = Files.readAllBytes(Paths.get(RESOURCES, "openpgpjs", "public-key.asc"));
		final byte[] privateKey = Files.readAllBytes(Paths.get(RESOURCES, "openpgpjs", "private-key.asc"));
		final KeyPairGenerator dkimKeyGenerator = KeyPairGenerator.getInstance("RSA");
		dkimKeyGenerator.initialize(1024);
		final byte[] dkimKey = dkimKeyGenerator.generateKeyPair().getPrivate().getEncoded();
		final Email signed = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
				.from("fixture@supersecret-testing-domain.com")
				.withRecipients(new Recipient(null, "receiver@example.com", TO, null))
				.withBounceTo("bounce@example.com")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotification(HEADERS_ONLY, FAILURE).build())
				.withSubject("8BITMIME protected transport")
				.withPlainText("Héllo over a server advertising 8BITMIME")
				.withContentEncodingConfig(ContentEncodingConfig.builder().withPlainTextContentTransferEncoding(ContentTransferEncoding.QUOTED_PRINTABLE).build())
				.signWithOpenPgp(OpenPgpSigningConfig.builder()
						.secretKeyRing(privateKey)
						.passphrase("openpgpjs-fixture-passphrase")
						.build())
				.signWithDomainKey(DkimConfig.builder()
						.dkimPrivateKeyData(dkimKey)
						.dkimSigningDomain("supersecret-testing-domain.com")
						.dkimSelector("selector")
						.build())
				.buildEmail();

		try (Mailer mailer = smtpMailer().buildMailer()) {
			mailer.getSession().getProperties().setProperty("mail.smtp.allow8bitmime", "true");
			mailer.sync().sendMail(signed);
			final MimeMessageAndEnvelope capturedMail = smtpServerExtension.getOnlyMessage();
			final MimeMessage captured = capturedMail.getMimeMessage();
			final Email verified = EmailConverter.mimeMessageToEmail(captured, null,
					OpenPgpReceiveConfig.builder().addVerificationKeyRing(publicKey).build());

			assertThat(capturedMail.getEnvelopeSender()).isEqualTo("bounce@example.com");
			assertThat(captured.getHeader("DKIM-Signature", null)).isNotBlank();
			assertThat(verified.getPlainText()).isEqualTo("Héllo over a server advertising 8BITMIME");
			assertThat(verified.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
			assertThat(mailer.getSession().getProperty("mail.smtp.allow8bitmime")).isEqualTo("true");
		}
	}

	private static SmimeSigningConfig outlookSigner() {
		return SmimeSigningConfig.builder().pkcs12Config(new File(RESOURCES_PKCS + "/smime_keystore.pkcs12"),
				"letmein", "smime_test_user_alias_rsa", "letmein").signatureAlgorithm(null).build();
	}

	@Test
	void deliversAnOutlookMessageWithTheDefaultSmimeSignature() throws Exception {
		final Email signed = archivedOutlookMeeting().signWithSmime(outlookSigner()).buildEmail();
		final MimeMessageAndEnvelope delivery = deliver(signed);
		assertEnvelopeMatches(delivery, signed);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email received = mimeMessageToEmail(wire);
		assertArchivedOutlookContent(signed, received);
		assertDetachedSignature(wire, "sha-256");
		assertVerifiedSignature(received, "2.16.840.1.101.3.4.2.1");
		assertUnencrypted(received);
	}

	@Test
	void deliversAnOutlookMessageSignedWithSha384AndDsa() throws Exception {
		final SmimeSigningConfig signer = SmimeSigningConfig.builder()
				.pkcs12Config(new File(RESOURCES_PKCS + "/smime_keystore.pkcs12"), "letmein", "smime_test_user_alias_dsa", "letmein")
				.signatureAlgorithm("SHA384withDSA").build();
		final Email signed = archivedOutlookMeeting().signWithSmime(signer).buildEmail();
		final MimeMessageAndEnvelope delivery = deliver(signed);
		assertEnvelopeMatches(delivery, signed);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email received = mimeMessageToEmail(wire);
		assertArchivedOutlookContent(signed, received);
		assertDetachedSignature(wire, "sha-384");
		assertVerifiedSignature(received, "2.16.840.1.101.3.4.2.2");
		assertUnencrypted(received);
	}

	@Test
	void anImportedOutlookMessageSkipsDefaultSigningAndStillAcceptsHeaderOverrides() throws Exception {
		final Email defaults = mail.emailBuilder().startingBlank()
				.signWithSmime(outlookSigner()).withHeader("X-Default-Policy", "sign").buildEmail();
		final Email overrides = mail.emailBuilder().startingBlank().withHeader("X-Delivery-Policy", "archive").buildEmail();
		final EmailPopulatingBuilder builder = archivedOutlookMeeting();
		final Email original = builder.buildEmail();
		assertThat(builder.getTemplateOptions().isIgnoreDefaults()).isTrue();
		try (Mailer governed = smtpMailer().withEmailDefaults(defaults).withEmailOverrides(overrides).buildMailer()) {
			assertThat(governed.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(original).getSmimeSigningConfig()).isNull();
			final MimeMessageAndEnvelope delivery = deliver(governed, original);
			assertEnvelopeMatches(delivery, original);
			final MimeMessage wire = delivery.getMimeMessage();
			assertThat(wire.getHeader("X-Default-Policy")).isNull();
			assertThat(wire.getHeader("X-Delivery-Policy")).containsExactly("archive");
			final Email received = mimeMessageToEmail(wire);
			assertArchivedOutlookContent(original, received);
			assertUnsigned(received);
			assertUnencrypted(received);
			assertThat(builder.getSmimeSigningConfig()).isNull();
			assertThat(received.getSmimeEncryptionConfig()).isNull();
		}
	}

	@Test
	public void testOutlookMessageWithNestedOutlookMessageAttachmentThatHasItsOwnNestedAttachment() throws IOException {
		final Email email;
		try (InputStream input = getClass().getResourceAsStream("/test-messages/#298 Email with nested msg with own attachment.msg")) {
			email = EmailConverter.outlookMsgToEmail(checkNonEmptyArgument(input, "input"));
		}

		assertThat(email.getAttachments()).hasSize(2);
		assertThat(email.getAttachments().get(1).getName()).isEqualTo("This msg file is an attachment.eml");

		final Email nestedEmail;
		try (InputStream emlInputstream = email.getAttachments().get(1).openStream()) {
			nestedEmail = EmailConverter.emlToEmail(emlInputstream);
		}

		EmailAssert.assertThat(nestedEmail).hasSubject("This msg file is an attachment");
		assertThat(normalizeNewlines(nestedEmail.getPlainText()))
				.isEqualTo("This is an email that will be attached to another email.\n");
		EmailAssert.assertThat(nestedEmail).hasOnlyRecipients(new Recipient("atmcquillen@gmail.com", "atmcquillen@gmail.com", TO, null));
		assertThat(nestedEmail.getAttachments()).hasSize(1);
		assertThat(nestedEmail.getAttachments().get(0).getName()).isEqualTo("Something.docx");
		assertThat(nestedEmail.getAttachments().get(0).getDataSource()).isNotNull();
	}

	@Test
	void deliversAnEncryptedOutlookMessage() throws Exception {
		final Email message = archivedOutlookMeeting().encryptWithSmime(SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt")).build()).buildEmail();
		final MimeMessageAndEnvelope delivery = deliver(message);
		assertEnvelopeMatches(delivery, message);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email decrypted = mimeMessageToEmailBuilder(wire, loadPkcs12KeyStore()).buildEmail();
		assertArchivedOutlookContent(message, decrypted);
		assertEncryptedEnvelope(wire, decrypted);
		assertUnsigned(decrypted);
	}

	@Test
	void deliversAnOutlookMessageEncryptedWithOaepAndAes256() throws Exception {
		final Email message = archivedOutlookMeeting().encryptWithSmime(SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt"))
				.keyEncapsulationAlgorithm("RSA_OAEP_SHA384").cipherAlgorithm("AES256_CBC").build()).buildEmail();
		final MimeMessageAndEnvelope delivery = deliver(message);
		assertEnvelopeMatches(delivery, message);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email decrypted = mimeMessageToEmailBuilder(wire, loadPkcs12KeyStore()).buildEmail();
		assertArchivedOutlookContent(message, decrypted);
		assertEncryptedEnvelope(wire, decrypted);
		assertUnsigned(decrypted);
	}

	@Test
	void aSignedOutlookMessageRetainsItsSignatureInsideTheEncryptedEnvelope() throws Exception {
		final Email message = archivedOutlookMeeting().signWithSmime(outlookSigner()).encryptWithSmime(SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt")).build()).buildEmail();
		final MimeMessageAndEnvelope delivery = deliver(message);
		assertEnvelopeMatches(delivery, message);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email decrypted = mimeMessageToEmailBuilder(wire, loadPkcs12KeyStore()).buildEmail();
		assertArchivedOutlookContent(message, decrypted);
		assertEncryptedEnvelope(wire, decrypted);
		assertVerifiedSignature(decrypted, "2.16.840.1.101.3.4.2.1");
	}

	@Test
	void decryptsAConfidentialReportAndPreservesItsReadReceiptDestination() throws Exception {
		final Email report = mail.emailBuilder().startingBlank()
				.from("Review board", "board@example.test").to("Reviewer", "reviewer@example.test")
				.withSubject("Confidential review").withPlainText("Open the attached findings.")
				.withHTMLText("<p>Open the attached findings.</p>")
				.withAttachment("findings.txt", "Review approved".getBytes(UTF_8), "text/plain")
				.withDispositionNotificationTo("ack@example.test")
				.withReturnReceiptTo("Receipt desk", "receipts@example.test")
				.withHeader("X-Classification", "draft")
				.encryptWithSmime(SmimeEncryptionConfig.builder()
						.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt")).build()).buildEmail();
		final Email defaults = mail.emailBuilder().startingBlank().withHeader("X-Department", "Audit").buildEmail();
		final Email overrides = mail.emailBuilder().startingBlank().withHeader("X-Classification", "confidential").buildEmail();
		final MimeMessageAndEnvelope delivery;
		try (Mailer governed = smtpMailer().withEmailDefaults(defaults).withEmailOverrides(overrides).buildMailer()) {
			delivery = deliver(governed, report);
		}
		assertEnvelopeMatches(delivery, report);
		final MimeMessage wire = delivery.getMimeMessage();
		final Email clear = mimeMessageToEmailBuilder(wire, loadPkcs12KeyStore()).buildEmail();
		assertEncryptedEnvelope(wire, clear);
		assertUnsigned(clear);
		EmailAssert.assertThat(clear).hasSubject("Confidential review").hasPlainText("Open the attached findings.")
				.hasHTMLText("<p>Open the attached findings.</p>")
				.hasFromRecipient(new Recipient("Review board", "board@example.test", null, null))
				.hasOnlyRecipients(new Recipient("Reviewer", "reviewer@example.test", TO, null))
				.hasDispositionNotificationTo(new Recipient(null, "ack@example.test", null, null))
				.hasReturnReceiptTo(new Recipient("Receipt desk", "receipts@example.test", null, null));
		assertThat(clear.getHeaders().get("X-Classification")).containsExactly("confidential");
		assertThat(clear.getHeaders().get("X-Department")).containsExactly("Audit");
		assertThat(clear.getAttachments()).singleElement().satisfies(file -> {
			assertThat(file.getName()).isEqualTo("findings.txt");
			assertThat(file.readAllData(UTF_8)).isEqualTo("Review approved");
		});
	}

	/**
	 * Tests that a per-recipient S/MIME certificate set directly on a {@link Recipient} is used to encrypt the message,
	 * even when no email-level {@code encryptWithSmime()} config is present.
	 * This exercises the new {@code encryptMessageWithSmimeForRecipients} code path.
	 */
	@Test
	public void createMailSession_SmimePerRecipientCert_encryptsWithRecipientCert() throws Exception {
		val recipientCert = SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt"))
				.build().getX509Certificate();

		// Build email with per-recipient cert only — no email-level encrypt config
		val received = deliver(mail.emailBuilder().startingBlank()
				.from("sender@test.com")
				.withRecipients(new Recipient("Benny", "benny.bottema@aegon.nl", TO, recipientCert))
				.withPlainText("Hello, this is per-recipient encrypted!")
				.withHTMLText("<html><body>Hello, this is per-recipient encrypted!</body></html>")
				.withSubject("Per-recipient S/MIME encryption test")
				.buildEmail());

		// Decrypt using the matching PKCS12 keystore — must succeed, proving the recipient cert was used
		val decryptedEmail = mimeMessageToEmailBuilder(received.getMimeMessage(), loadPkcs12KeyStore()).buildEmail();

		assertThat(normalizeNewlines(decryptedEmail.getPlainText()).trim()).isEqualTo("Hello, this is per-recipient encrypted!");
		assertEncryptedEnvelope(received.getMimeMessage(), decryptedEmail);
		assertUnsigned(decryptedEmail);
	}

	/**
	 * Tests that the per-recipient certificate (level 2) takes precedence over the email-level default cert (levels 4/5).
	 * <p>
	 * Strategy: the email-level config carries the CA certificate (which does not match our PKCS12 decryption keystore),
	 * while the TO recipient carries the correct user certificate.  If the recipient cert wins, decryption succeeds.
	 * If the email-level cert had been used instead, decryption would fail (wrong key).
	 */
	@Test
	public void createMailSession_SmimePerRecipientCert_recipientCertTakesPrecedenceOverEmailLevelCert() throws Exception {
		// Correct cert — matches the PKCS12 decryption keystore
		val correctCert = SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt"))
				.build().getX509Certificate();
		// Wrong cert (CA cert) — encrypting with this would make our PKCS12 key unable to decrypt
		val wrongCert = SmimeEncryptionConfig.builder()
				.x509Certificate(new File(RESOURCES_PKCS + "/ca.crt"))
				.build().getX509Certificate();

		val received = deliver(mail.emailBuilder().startingBlank()
				.from("sender@test.com")
				.withRecipients(new Recipient("Benny", "benny.bottema@aegon.nl", TO, correctCert))
				.encryptWithSmime(SmimeEncryptionConfig.builder().x509Certificate(wrongCert).build()) // email-level: wrong cert
				.withPlainText("Precedence test body")
				.withHTMLText("<html><body>Precedence test body</body></html>")
				.withSubject("Per-recipient S/MIME precedence test")
				.buildEmail());

		// If recipient cert (correct) took precedence → decryption succeeds.
		// If email-level cert (wrong CA cert) had been used instead → decryption would fail.
		val decryptedEmail = mimeMessageToEmailBuilder(received.getMimeMessage(), loadPkcs12KeyStore()).buildEmail();
		assertThat(normalizeNewlines(decryptedEmail.getPlainText()).trim()).isEqualTo("Precedence test body");
	}

	private static List<ValueInspection> deliveredContent(final Email email) {
		final List<ValueInspection> content = new ArrayList<>();
		if (email.getPlainText() != null) {
			content.add(email.getInspection().getPlainText());
		}
		if (email.getHTMLText() != null) {
			content.add(email.getInspection().getHTMLText());
		}
		for (int index = 0; index < email.getAttachments().size(); index++) {
			content.add(email.getInspection().getAttachment(index));
		}
		for (int index = 0; index < email.getEmbeddedImages().size(); index++) {
			content.add(email.getInspection().getEmbeddedImage(index));
		}
		return content;
	}

	private static void assertVerifiedSignature(final Email email, final String hashOid) {
		assertThat(email.getInspection().getSmime().getSignatures()).singleElement().satisfies(signature -> {
			assertThat(signature.getStatus()).isEqualTo(SignatureVerification.VERIFIED);
			assertThat(signature.getSignerName()).contains("Benny Bottema");
			assertThat(signature.getSigningKeyFingerprint()).isNotBlank();
			assertThat(signature.getHashAlgorithm()).isEqualTo(hashOid);
		});
		assertThat(deliveredContent(email)).isNotEmpty().allSatisfy(part -> {
			assertThat(part.getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
			assertThat(part.getSignatures()).singleElement().satisfies(signature ->
					assertThat(signature.getCoverage()).isEqualTo(ProtectionCoverage.FULL));
		});
	}

	private static void assertUnsigned(final Email email) {
		assertThat(email.getInspection().getSmime().getSignatures()).isEmpty();
		assertThat(deliveredContent(email)).isNotEmpty().allSatisfy(part -> {
			assertThat(part.getSignatureStatus()).isEqualTo(SignatureStatus.UNSIGNED);
			assertThat(part.getSignatures()).isEmpty();
		});
	}

	private static void assertDetachedSignature(final MimeMessage wire, final String digest) throws MessagingException {
		final ContentType type = new ContentType(wire.getContentType());
		assertThat(type.getBaseType()).isEqualToIgnoringCase("multipart/signed");
		assertThat(type.getParameter("protocol")).isEqualToIgnoringCase("application/pkcs7-signature");
		assertThat(type.getParameter("micalg")).isEqualToIgnoringCase(digest);
	}

	private static void assertEncryptedEnvelope(final MimeMessage wire, final Email decrypted) throws MessagingException {
		final ContentType type = new ContentType(wire.getContentType());
		assertThat(type.getBaseType()).isEqualToIgnoringCase("application/pkcs7-mime");
		assertThat(type.getParameter("smime-type")).isEqualToIgnoringCase("enveloped-data");
		assertThat(type.getParameter("name")).isEqualTo("smime.p7m");
		assertThat(decrypted.getInspection().getSmime().getDecryptions()).singleElement()
				.satisfies(attempt -> assertThat(attempt.getStatus()).isEqualTo(DecryptionStatus.DECRYPTED));
		assertThat(deliveredContent(decrypted)).isNotEmpty().allSatisfy(part ->
				assertThat(part.getEncryptionStatus()).isEqualTo(EncryptionStatus.DECRYPTED));
	}

	private static void assertUnencrypted(final Email email) {
		assertThat(email.getInspection().getSmime().getDecryptions()).isEmpty();
		assertThat(deliveredContent(email)).isNotEmpty().allSatisfy(part ->
				assertThat(part.getEncryptionStatus()).isEqualTo(EncryptionStatus.NOT_ENCRYPTED));
	}

	private void assertArchivedOutlookContent(final Email submitted, final Email email) {
		assertThat(email.getId()).isEqualTo("<1514160588.6.1488712291622@Moonbeast>");
		assertThat(email.getSentDateAsInstant()).isEqualTo(Instant.parse("2017-03-05T11:11:31Z"));
		assertThat(email.getBounceToRecipient()).isNull();
		assertThat(email.getCalendarText()).isNull();
		assertThat(email.getCalendarMethod()).isNull();
		assertThat(email.getDispositionNotificationToRecipients()).isEmpty();
		assertThat(email.getReturnReceiptToRecipients()).isEmpty();
		assertThat(email.getOverrideReceivers()).isEmpty();
		EmailAssert.assertThat(email).hasSubject("hey")
				.hasFromRecipient(new Recipient("lollypop", "b.bottema@projectnibble.org", null, null))
				.hasOnlyRecipients(new Recipient("Bottema, Benny", "benny.bottema@aegon.nl", TO, null))
				.hasReplyToRecipients(new Recipient("lollypop-replyto", "lo.pop.replyto@somemail.com", null, null));
		assertThat(normalizeNewlines(email.getPlainText())).isEqualTo("We should meet up!\n");
		assertThat(normalizeNewlines(email.getHTMLText())).isEqualTo(
				"<b>We should meet up!</b><img src=\"cid:thumbsup\">");
		assertThat(email.getAttachments()).extracting(AttachmentResource::getName)
				.containsExactlyInAnyOrder("dresscode.txt", "location.txt");
		assertThat(email.getAttachments()).allSatisfy(attachment -> {
			assertAttachmentMetadata(attachment, "text/plain", attachment.getName());
			assertThat(attachment.getContentTransferEncoding()).isEqualTo(BIT7);
		});
		assertThat(email.getAttachments()).extracting(AttachmentResource::getName, attachment -> normalizeNewlines(attachment.readAllData()))
				.containsExactlyInAnyOrder(tuple("dresscode.txt", "Black Tie Optional"), tuple("location.txt", "On the moon!"));
		assertThat(email.getEmbeddedImages()).singleElement().satisfies(image -> {
			assertAttachmentMetadata(image, "image/png", "thumbsup");
			assertThat(image.getContentTransferEncoding()).isEqualTo(ContentTransferEncoding.BASE_64);
			assertThat(image.readAllBytes()).containsExactly(submitted.getEmbeddedImages().get(0).readAllBytes());
		});
	}

	private static ContentType parseContentType(final String value) {
		try {
			return new ContentType(value);
		} catch (final ParseException invalidContentType) {
			throw new AssertionError("Invalid resource Content-Type: " + value, invalidContentType);
		}
	}

	@Test
	public void replyAllAndSingleReplyKeepTheirRecipientsAndThread() throws Exception {
		final Email archived = archivedOutlookMeeting().buildEmail();
		assertThat(archived.getHeaders()).containsEntry("Sender", singletonList("Benny Bottema <b.bottema@gmail.com>"));
		try (Mailer mailer = smtpMailer().buildMailer()) {
			final MimeMessageAndEnvelope first = deliver(mailer, archived);
			assertEnvelopeMatches(first, archived);
			assertThat(first.getMimeMessage().getHeader("Sender")).isNull();
			final Email delivered = mimeMessageToEmailBuilder(first.getMimeMessage()).buildEmail();
			assertArchivedOutlookContent(archived, delivered);
			archived.getHeaders().forEach((name, values) -> {
				if (name.regionMatches(true, 0, "X-", 0, 2)) {
					assertThat(delivered.getHeaders()).containsEntry(name, values);
				}
			});
			final MimeMessageAndEnvelope second = deliver(mailer, delivered);
			assertEnvelopeMatches(second, delivered);
			final Email receivedOriginal = mimeMessageToEmail(second.getMimeMessage());
			assertArchivedOutlookContent(archived, receivedOriginal);
			final String parentId = receivedOriginal.getId();

			// Reply to every original recipient.
			Email replyAll = mail.emailBuilder()
					.replyingToAll(receivedOriginal)
					.from("coordinator@example.test")
					.withPlainText("I can attend the meeting.")
					.buildEmail();

			// test received reply to initial mail
			mailer.sync().sendMail(replyAll);
			MimeMessage receivedMimeMessageReply1 = smtpServerExtension.getMessage("lo.pop.replyto@somemail.com");
			MimeMessage receivedMimeMessageReply2 = smtpServerExtension.getMessage("benny.bottema@aegon.nl");
			Email receivedReply1 = mimeMessageToEmail(receivedMimeMessageReply1);
			Email receivedReply2 = mimeMessageToEmail(receivedMimeMessageReply2);

			assertThat(receivedReply1).isEqualTo(receivedReply2);
			EmailAssert.assertThat(receivedReply1).hasSubject("Re: hey");
			EmailAssert.assertThat(receivedReply1).hasOnlyRecipients(
					new Recipient("lollypop-replyto", "lo.pop.replyto@somemail.com", TO, null),
					new Recipient("Bottema, Benny", "benny.bottema@aegon.nl", TO, null)
			);

			assertThat(receivedReply1.getHeaders()).contains(entry("In-Reply-To", singletonList(parentId)));
			assertThat(receivedReply1.getHeaders()).contains(entry("References", singletonList(parentId)));
			assertThat(smtpServerExtension.getMessages()).isEmpty();

			// Start a single-recipient reply from the same delivered message.
			Email reply = mail.emailBuilder()
					.replyingTo(receivedOriginal)
					.from("Coordinator", "coordinator@example.test")
					.withPlainText("Please reserve a seat.")
					.buildEmail();

			// test received reply to initial mail
			mailer.sync().sendMail(reply);
			MimeMessage receivedMimeMessageReply = smtpServerExtension.getOnlyMessage("lo.pop.replyto@somemail.com");
			Email receivedReply = mimeMessageToEmail(receivedMimeMessageReply);

			EmailAssert.assertThat(receivedReply).hasSubject("Re: hey");
			EmailAssert.assertThat(receivedReply).hasOnlyRecipients(new Recipient("lollypop-replyto", "lo.pop.replyto@somemail.com", TO, null));
			assertThat(receivedReply.getHeaders()).contains(entry("In-Reply-To", singletonList(parentId)));
			assertThat(receivedReply.getHeaders()).contains(entry("References", singletonList(parentId)));

			final Email replyForResend = mimeMessageToEmailBuilder(receivedMimeMessageReply).buildEmail();
			final MimeMessageAndEnvelope resent = deliver(mailer, replyForResend);
			assertEnvelopeMatches(resent, replyForResend);
			final Email redeliveredReply = mimeMessageToEmail(resent.getMimeMessage());
			assertThat(redeliveredReply.getId()).isEqualTo(receivedReply.getId());
			assertThat(redeliveredReply.getPlainText()).isEqualTo("Please reserve a seat.");
			assertThat(redeliveredReply.getHTMLText()).isEqualTo(receivedReply.getHTMLText());
			assertThat(redeliveredReply.getHeaders()).containsEntry("References", singletonList(parentId));

			Email replyToReply = mail.emailBuilder()
					.replyingTo(redeliveredReply)
					.from("Facilities", "facilities@example.test")
					.withPlainText("Your seat is reserved.")
					.buildEmail();

			// test received reply to initial mail
			mailer.sync().sendMail(replyToReply);
			MimeMessage receivedMimeMessageReplyToReply = smtpServerExtension.getOnlyMessage("coordinator@example.test");
			Email receivedReplyToReply = mimeMessageToEmail(receivedMimeMessageReplyToReply);

			EmailAssert.assertThat(receivedReplyToReply).hasSubject("Re: hey");
			EmailAssert.assertThat(receivedReplyToReply).hasOnlyRecipients(new Recipient("Coordinator", "coordinator@example.test", TO, null));
			assertThat(receivedReplyToReply.getHeaders()).contains(entry("In-Reply-To", singletonList(redeliveredReply.getId())));

			val references = format("%s %s", parentId, redeliveredReply.getId());
			assertThat(receivedReplyToReply.getHeaders()).contains(entry("References", singletonList(references)));
		}
	}

	private void assertAttachmentMetadata(AttachmentResource attachment, String mimeType, String filename) {
		final ContentType contentType = parseContentType(attachment.getDataSource().getContentType());
		assertThat(contentType.getBaseType()).isEqualTo(mimeType);
		assertThat(contentType.getParameter("name")).isEqualTo(filename);
		assertThat(contentType.getParameterList().size()).isEqualTo(1);
		assertThat(attachment.getName()).isEqualTo(filename);
	}

	@Test
	public void testMaximumEmailSize() throws Exception {
		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withSMTPServer("localhost", smtpServerExtension.getPort(), USERNAME, PASSWORD)
				.withValidationConfig(ValidationConfig.builder().withMaximumEmailSize(4).build())
				.buildMailer();

		sendAndVerifyEmailTooBigException(mailer);
	}

	@Test
	public void testMaximumEmailSize_CustomMailer() throws Exception {
		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withCustomMailer(new CustomMailer() {
					@Override
					public void testConnection(@NotNull OperationalConfig operationalConfig, @NotNull Session session) {
						throw new RuntimeException("should reach here");
					}

					@Override
					public void sendMessage(@NotNull OperationalConfig operationalConfig, @NotNull Session session, @NotNull Email email, @NotNull MimeMessage message) {
						throw new RuntimeException("should reach here");
					}
				})
				.withValidationConfig(ValidationConfig.builder().withMaximumEmailSize(4).build())
				.buildMailer();

		sendAndVerifyEmailTooBigException(mailer);
	}

	private static void sendAndVerifyEmailTooBigException(Mailer mailer) throws Exception {
		val email = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
				.withPlainText("non empty text")
				.withSubject("email size test")
				.from("a@b.com")
				.withRecipients(new Recipient(null, "a@b.com", TO, null))
				.buildEmail();

		try (Mailer ownedMailer = mailer) {
			assertThatThrownBy(() -> ownedMailer.sync().sendMail(email))
					.isInstanceOf(EmailTooBigException.class)
					.isInstanceOf(org.simplejavamail.MailException.class)
					.hasMessageContaining("bytes exceeds maximum allowed size of 4 bytes");
		}
	}

	@Test
	public void testNonASCIIAttachementNames() throws Exception {
		val email = EmailConverter.emlToEmail(new File(RESOURCE_TEST_MESSAGES + "/#293 Email with vers quoted printable.eml"));

		val receivedEmail = mimeMessageToEmail(deliver(email).getMimeMessage());

		assertThat(receivedEmail.getAttachments()).hasSize(1);

		val attachment = receivedEmail.getAttachments().get(0);

		assertThat(attachment.getName()).isEqualTo("Configure_SSO_for_Admin_Console_Access_\u2013_Silverfort.pdf.html");
		assertThat(attachment.getDescription()).isEqualTo("Configure_SSO_for_Admin_Console_Access_\u2013_Silverfort.pdf.html");
		assertThat(attachment.getContentTransferEncoding()).isEqualTo(ContentTransferEncoding.BASE_64);
	}
}
