package org.simplejavamail.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.ValueAvailability;
import org.simplejavamail.api.email.EmailProperty;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.EmailTooBigException;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.mailer.internal.MailRehearsalImpl;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.email.EmailProperty.BCC_RECIPIENTS;
import static org.simplejavamail.api.email.EmailProperty.DELIVERY_STATUS_NOTIFICATION;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.NEVER;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption.HEADERS_ONLY;

class MailQueueFinalizationTest {

	private static final String BUYER = "buyer@example.org";
	private static final String ARCHIVE = "archive@example.org";
	private static final String DELIVERY = "delivery@example.org";
	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

	@Test
	void aRenamedArchiveTemplateKeepsItsPrivateDeliveryRequirement() throws Exception {
		final SimpleJavaMail owner = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final SimpleJavaMail naming = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.name", "Accounts")).load());
		final Email archived = owner.emailBuilder().startingBlank().buildEmailCompletedWithDefaultsAndOverrides();
		final Email renamed;
		try (Mailer namingMailer = naming.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			renamed = namingMailer.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(archived);
		}
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.withPlainText("Invoice").withOverrideReceivers(mail.recipientBuilder().to(DELIVERY)).buildEmail();
		try (Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true)
				.withEmailDefaults(renamed).buildMailer()) {
			final MailRehearsal prepared = worker.rehearse(draft);
			assertThat(prepared.getEnvelopeRecipients()).containsExactly(DELIVERY, ARCHIVE);
			assertThat(new String(prepared.getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", ARCHIVE);
			assertThat(mail.integration().finalizeForQueue(prepared).getDeliveryEnvelope())
					.isEqualTo(prepared.getDeliveryEnvelope());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void selectedTemplateValuesCarryOnlyTheirOwnSubmissionRestrictions(final boolean override) throws Exception {
		final Email template = approvedTemplate();
		final var builder = mail.mailerBuilder().withTransportModeLoggingOnly(true);
		if (override) {
			builder.withEmailOverrides(template);
		} else {
			builder.withEmailDefaults(template);
		}
		final var draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<template@example.org>").withPlainText("Invoice");
		try (Mailer worker = builder.buildMailer()) {
			final MailRehearsal inherited = worker.rehearse(draft.buildEmail());
			assertThat(inherited.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(new String(inherited.getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", ARCHIVE);
			assertThat(inherited.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isTrue();
			assertThat(mail.integration().finalizeForQueue(inherited).getDeliveryEnvelope()).isEqualTo(inherited.getDeliveryEnvelope());

			draft.withTemplateOptions(skipTemplateField(override, BCC_RECIPIENTS));
			final MailRehearsal notificationOnly = worker.rehearse(draft.buildEmail());
			assertThat(notificationOnly.getEnvelopeRecipients()).containsExactly(BUYER);
			assertThat(notificationOnly.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isTrue();

			draft.withTemplateOptions(skipTemplateField(override, DELIVERY_STATUS_NOTIFICATION));
			final MailRehearsal archiveOnly = worker.rehearse(draft.buildEmail());
			assertThat(archiveOnly.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(new String(archiveOnly.getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", ARCHIVE);
			assertThat(archiveOnly.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isFalse();
		}
	}

	private static EmailTemplateOptions skipTemplateField(final boolean override, final EmailProperty field) {
		final var options = EmailTemplateOptions.builder();
		return (override ? options.dontApplyOverrideValueFor(field) : options.dontApplyDefaultValueFor(field)).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void anExplicitDeliveryListIncludesOnlyTheArchivesSelectedFromTheTemplate(final boolean override) throws Exception {
		final Email template = approvedTemplate();
		final var builder = mail.mailerBuilder().withTransportModeLoggingOnly(true);
		if (override) {
			builder.withEmailOverrides(template);
		} else {
			builder.withEmailDefaults(template);
		}
		final var draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<redirected@example.org>").withPlainText("Invoice")
				.withOverrideReceivers(mail.recipientBuilder().to(DELIVERY));
		try (Mailer worker = builder.buildMailer()) {
			final MailRehearsal inherited = worker.rehearse(draft.buildEmail());
			assertThat(inherited.getEnvelopeRecipients()).containsExactly(DELIVERY, ARCHIVE);
			assertThat(inherited.getEffectiveEmail().getOverrideReceivers()).extracting(Recipient::getAddress)
					.containsExactly(DELIVERY, ARCHIVE);
			assertThat(worker.rehearse(inherited.getEffectiveEmail()).getEnvelopeRecipients()).containsExactly(DELIVERY, ARCHIVE);
			assertThat(mail.integration().finalizeForQueue(inherited).getDeliveryEnvelope()).isEqualTo(inherited.getDeliveryEnvelope());

			// A matching submitted Bcc displaces the template value and has no archive requirement of its own.
			assertThat(worker.rehearse(draft.bcc(ARCHIVE).buildEmail()).getEnvelopeRecipients()).containsExactly(DELIVERY);
			draft.clearRecipients().to(BUYER).withTemplateOptions(skipTemplateField(override, BCC_RECIPIENTS));
			assertThat(worker.rehearse(draft.buildEmail()).getEnvelopeRecipients()).containsExactly(DELIVERY);
		}
	}

	@Test
	void copiedAndLocalArchiveRequirementsRespectExplicitRecipientOrderAndPreferences() throws Exception {
		final String localArchive = "local@example.org";
		final SimpleJavaMail local = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", localArchive)).load());
		final var copy = mail.emailBuilder().copying(roundTrip(approvedTemplate())).from("billing@example.org").to(BUYER)
				.fixingMessageId("<copied@example.org>").withPlainText("Invoice")
				.withOverrideReceivers(mail.recipientBuilder().to(DELIVERY));
		try (Mailer worker = local.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final MailRehearsal inherited = worker.rehearse(copy.buildEmail());
			assertThat(inherited.getEnvelopeRecipients()).containsExactly(DELIVERY, localArchive, ARCHIVE);
			assertThat(new String(inherited.getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", localArchive, ARCHIVE);
			final Recipient first = new Recipient(null, ARCHIVE, null, null, List.of(NEVER));
			final Recipient second = new Recipient(null, ARCHIVE, null, null, List.of(FAILURE));
			final Email explicit = copy.clearOverrideReceivers()
					.withOverrideReceivers(first, mail.recipientBuilder().to(DELIVERY), second).buildEmail();
			final Email saved = mail.integration().finalizeForQueue(worker, explicit);
			assertThat(saved.getDeliveryEnvelope().getRecipients()).containsExactly(
					first, new Recipient(null, DELIVERY, null, null), second, new Recipient(null, localArchive, null, null));
			assertThat(worker.rehearse(saved).getDeliveryEnvelope()).isEqualTo(saved.getDeliveryEnvelope());
			assertThat(worker.rehearse(copy.clearRecipients().to(BUYER).clearOverrideReceivers()
					.withOverrideReceivers(mail.recipientBuilder().to(DELIVERY)).buildEmail()).getEnvelopeRecipients())
					.containsExactly(DELIVERY, localArchive);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void aDifferentOccurrenceOfTheSameAddressCannotSupplyTheArchivePreference(final boolean alsoLockedOnWorker) throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email template = company.emailBuilder().startingBlank().withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS))
				.withRecipients(new Recipient(null, ARCHIVE, BCC, null, List.of(NEVER)))
				.buildEmailCompletedWithDefaultsAndOverrides();
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<distinct@example.org>").withPlainText("Invoice")
				.withRecipients(new Recipient(null, ARCHIVE, BCC, null, List.of(FAILURE)))
				.withOverrideReceivers(mail.recipientBuilder().to(DELIVERY)).buildEmail();
		try (Mailer worker = (alsoLockedOnWorker ? company : mail).mailerBuilder().withTransportModeLoggingOnly(true).withEmailDefaults(template).buildMailer()) {
			final MailRehearsal inherited = worker.rehearse(draft);
			assertThat(inherited.getEnvelopeRecipients()).containsExactly(DELIVERY, ARCHIVE);
			assertThat(inherited.getDeliveryEnvelope().getRecipients().get(1).getDeliveryStatusNotificationNotifyOptions())
					.containsExactly(NEVER);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void anExtraLocalCopyUsesTheRemainingPreferenceInDeliveryOrder(final boolean approvedFirst) throws Exception {
		final var approval = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final var sending = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE + "," + ARCHIVE)).load());
		final var approved = approval.emailBuilder().startingBlank().withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS))
				.withRecipients(new Recipient(null, ARCHIVE, BCC, null, List.of(NEVER)))
				.buildEmailCompletedWithDefaultsAndOverrides();
		final var draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<two@example.org>").withPlainText("Invoice")
				.withRecipients(new Recipient(null, ARCHIVE, BCC, null, List.of(FAILURE)))
				.withOverrideReceivers(mail.recipientBuilder().to(DELIVERY)).buildEmail();
		final var builder = sending.mailerBuilder().withTransportModeLoggingOnly(true);
		if (approvedFirst) {
			builder.withEmailOverrides(approved);
		} else {
			builder.withEmailDefaults(approved);
		}
		try (Mailer worker = builder.buildMailer()) {
			final var preview = worker.rehearse(draft);
			assertThat(preview.getDeliveryEnvelope().getRecipients()).containsExactly(
					new Recipient(null, DELIVERY, null, null),
					new Recipient(null, ARCHIVE, null, null, List.of(approvedFirst ? NEVER : FAILURE)),
					new Recipient(null, ARCHIVE, null, null, List.of(approvedFirst ? FAILURE : NEVER)));
			assertThat(worker.rehearse(preview.getEffectiveEmail()).getDeliveryEnvelope()).isEqualTo(preview.getDeliveryEnvelope());
		}
	}

	@Test
	void repeatedArchiveRequirementsRetainEachOccurrenceAcrossApprovalAndRedirection() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE + "," + ARCHIVE)).load());
		final var draft = company.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<repeated@example.org>").withPlainText("Invoice")
				.withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS))
				.withRecipients(new Recipient(null, ARCHIVE, BCC, null, List.of(FAILURE)),
						new Recipient(null, ARCHIVE, BCC, null, List.of(NEVER)));
		final Email approved = roundTrip(draft.buildEmailCompletedWithDefaultsAndOverrides());
		final Recipient redirect = mail.recipientBuilder().to(DELIVERY);
		try (Mailer original = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
		     Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final Email direct = draft.withOverrideReceivers(redirect).buildEmail();
			final Email redirected = mail.emailBuilder().copying(approved).withOverrideReceivers(redirect).buildEmail();
			final MailRehearsal first = original.rehearse(direct);
			final MailRehearsal second = worker.rehearse(redirected);
			assertThat(first.getDeliveryEnvelope().getRecipients()).containsExactly(
					new Recipient(null, DELIVERY, null, null), new Recipient(null, ARCHIVE, null, null, List.of(FAILURE)),
					new Recipient(null, ARCHIVE, null, null, List.of(NEVER)));
			assertThat(second.getDeliveryEnvelope()).isEqualTo(first.getDeliveryEnvelope());
			assertThat(original.rehearse(second.getEffectiveEmail()).getDeliveryEnvelope()).isEqualTo(first.getDeliveryEnvelope());
		}
	}

	@Test
	void twoSelectedArchiveOccurrencesKeepTheirOwnPreferencesWhenTheWorkerRedirectsDelivery() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final var failureCopy = new Recipient(null, ARCHIVE, BCC, null, List.of(FAILURE));
		final var neverCopy = new Recipient(null, ARCHIVE, BCC, null, List.of(NEVER));
		final var template = company.emailBuilder().startingBlank().withRecipients(neverCopy)
				.withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS)).buildEmailCompletedWithDefaultsAndOverrides();
		final var draft = company.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.withRecipients(failureCopy).withPlainText("Invoice").withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS))
				.buildEmailCompletedWithDefaultsAndOverrides();
		final var redirect = mail.recipientBuilder().to(DELIVERY);
		try (Mailer approval = mail.mailerBuilder().withEmailOverrides(template).withTransportModeLoggingOnly(true).buildMailer();
		     Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final Email approved = roundTrip(approval.rehearse(draft).getEffectiveEmail());
			assertThat(approved.getBccRecipients()).containsExactly(neverCopy, failureCopy);
			final Email redirected = mail.emailBuilder().copying(approved).withOverrideReceivers(redirect).buildEmail();
			final var result = worker.rehearse(redirected);
			assertThat(result.getDeliveryEnvelope().getRecipients()).containsExactly(
					new Recipient(null, DELIVERY, null, null), new Recipient(null, ARCHIVE, null, null, List.of(NEVER)),
					new Recipient(null, ARCHIVE, null, null, List.of(FAILURE)));
			assertThat(approval.rehearse(result.getEffectiveEmail()).getDeliveryEnvelope()).isEqualTo(result.getDeliveryEnvelope());
			assertThat(mail.integration().finalizeForQueue(result).getDeliveryEnvelope()).isEqualTo(result.getDeliveryEnvelope());
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"To", "Cc"})
	void replacingAVisibleRecipientRestoresTheRequiredArchiveBeforeSubmission(final String header) throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email approved = company.emailBuilder().startingBlank().from("billing@example.org").withHeader(header, ARCHIVE)
				.fixingMessageId("<visible@example.org>").withPlainText("Invoice")
				.withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS)).buildEmailCompletedWithDefaultsAndOverrides();
		assertThat(approved.getBccRecipients()).isEmpty();
		final Email edited = mail.emailBuilder().copying(roundTrip(approved)).withHeader(header, BUYER, true).buildEmail();
		try (RecordingSmtpServer relay = new RecordingSmtpServer();
		     Mailer worker = mail.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
				     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build()).buildMailer()) {
			final var preview = worker.rehearse(edited);
			assertThat(preview.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(preview.getEffectiveEmail().getBccRecipients()).extracting(Recipient::getAddress).containsExactly(ARCHIVE);
			assertThat(preview.getEffectiveEmail().getInspection().getBccRecipients().getAvailability()).isEqualTo(ValueAvailability.PRESENT);
			assertThat(worker.rehearse(preview.getEffectiveEmail()).getDeliveryEnvelope()).isEqualTo(preview.getDeliveryEnvelope());
			for (Email message : List.of(edited, mail.integration().finalizeForQueue(preview))) {
				assertThat(worker.sync().sendMail(message).getAcceptedRecipients()).containsExactly(BUYER, ARCHIVE);
			}
			assertThat(relay.messages()).hasSize(2).allSatisfy(bytes -> assertThat(new String(bytes, US_ASCII))
					.contains(header + ": " + BUYER).doesNotContain("Bcc:", ARCHIVE));
		}
	}

	@Test
	void anArchiveAlreadyCoveredByTheVisibleAddressSurvivesRedirectionOfTheApprovedDraft() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email approved = company.emailBuilder().startingBlank().from("billing@example.org").to(ARCHIVE)
				.fixingMessageId("<same@example.org>").withPlainText("Invoice")
				.withTemplateOptions(skipTemplateField(false, BCC_RECIPIENTS)).buildEmailCompletedWithDefaultsAndOverrides();
		assertThat(approved.getBccRecipients()).isEmpty();
		final Email redirected = mail.emailBuilder().copying(approved).withOverrideReceivers(mail.recipientBuilder().to(DELIVERY)).buildEmail();
		try (Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			assertThat(worker.rehearse(redirected).getEnvelopeRecipients()).containsExactly(DELIVERY, ARCHIVE);
		}
	}

	@Test
	void probingAndSubmittingQueuedMailUseTheSameInternationalFromHeader() throws Exception {
		final Email draft = mail.emailBuilder().startingBlank().from("josé@example.org").to(BUYER)
				.withPlainText("Invoice").buildEmail();
		try (RecordingSmtpServer relay = new RecordingSmtpServer((peer, connection) -> {
			connection.greet(peer, "250-localhost\r\n250 SMTPUTF8");
			connection.acceptMessages(peer);
		}); Mailer worker = mail.mailerBuilder().withSMTPServer("localhost", relay.port())
				.withTransportStrategy(TransportStrategy.SMTP)
				.withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build()).buildMailer()) {
			final Email queued = mail.integration().finalizeForQueue(worker.rehearse(draft));
			assertThat(queued.getDeliveryEnvelope().getSender()).isNull();
			assertThat(worker.sync().probe().recipients(queued).isSuccessful()).isTrue();
			assertThat(relay.messages()).isEmpty();
			worker.sync().sendMail(queued);
			// The recorder stores each wire octet as one character, including multi-byte SMTPUTF8 addresses.
			final String command = new String("MAIL FROM:<josé@example.org> SMTPUTF8".getBytes(StandardCharsets.UTF_8),
					StandardCharsets.ISO_8859_1);
			assertThat(relay.commands()).filteredOn(line -> line.startsWith("MAIL FROM:")).containsExactly(command, command);
			assertThat(relay.messages()).containsExactly(mail.converter().fromEmail(queued).toEmlBytes());
		}
	}

	@Test
	void theRelayReceivesTheSameSenderAndNotificationChoicesForComposedAndQueuedMail() throws Exception {
		final var options = SmtpDeliveryOptions.builder().withDeliveryStatusNotification(HEADERS_ONLY, FAILURE)
				.fixingEnvelopeId("invoice-42").withSendingToAcceptedRecipients(false).build();
		final Email template = mail.emailBuilder().copying(approvedTemplate()).withBounceTo("returns@example.org")
				.withSmtpDeliveryOptions(options).buildEmail();
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<invoice-42@example.org>").withPlainText("Invoice")
				.withOverrideReceivers(new Recipient(null, DELIVERY, null, null, List.of(NEVER))).buildEmail();
		try (RecordingSmtpServer relay = new RecordingSmtpServer((peer, connection) -> {
			connection.greet(peer, "250-localhost\r\n250 DSN");
			connection.acceptMessages(peer);
		}); Mailer worker = mail.mailerBuilder().withEmailDefaults(template).withSMTPServer("localhost", relay.port())
				.withTransportStrategy(TransportStrategy.SMTP)
				.withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build()).buildMailer()) {
			final Email queued = mail.integration().finalizeForQueue(worker, draft);
			assertThat(queued.getDeliveryEnvelope().getSender()).isEqualTo("returns@example.org");
			assertThat(queued.getDeliveryEnvelope().getSmtpDeliveryOptions()).isEqualTo(options);
			assertThat(queued.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isTrue();
			for (final Email invoice : List.of(draft, queued)) {
				assertThat(worker.sync().sendMail(invoice).getAcceptedRecipients()).containsExactly(DELIVERY, ARCHIVE);
			}
			final String sender = "MAIL FROM:<returns@example.org> RET=HDRS ENVID=invoice-42";
			final String destination = "RCPT TO:<delivery@example.org> NOTIFY=NEVER ORCPT=rfc822;delivery@example.org";
			final String archive = "RCPT TO:<archive@example.org> NOTIFY=FAILURE ORCPT=rfc822;archive@example.org";
			assertThat(relay.commands()).filteredOn(command -> command.startsWith("MAIL FROM:") || command.startsWith("RCPT TO:"))
					.containsExactly(sender, destination, archive, sender, destination, archive);
			assertThat(relay.messages()).hasSize(2).allSatisfy(bytes -> assertThat(new String(bytes, US_ASCII))
					.contains("To: " + BUYER).doesNotContain("Bcc:", ARCHIVE, DELIVERY));
			assertThat(relay.messages().get(1)).isEqualTo(mail.converter().fromEmail(queued).toEmlBytes());
		}
	}

	@Test
	void aSkippedTemplateOccurrenceAndDisplacedRequestCannotChangeTheSubmittedChoices() throws Exception {
		final Email template = approvedTemplate();
		final var draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.bcc(ARCHIVE).fixingMessageId("<submitted@example.org>").withPlainText("Invoice")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotificationNotifyOptions(FAILURE).build()).buildEmail();
		try (Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true).withEmailDefaults(template).buildMailer()) {
			final MailRehearsal submitted = worker.rehearse(draft);
			assertThat(submitted.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(new String(submitted.getEmlBytes(), US_ASCII)).contains("Bcc: " + ARCHIVE);
			assertThat(submitted.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isFalse();
		}
	}

	@Test
	void replacementValuesDoNotInheritRestrictionsFromAnEarlierTemplate() throws Exception {
		final Email required = approvedTemplate();
		final Email optional = mail.emailBuilder().startingBlank().bcc(ARCHIVE)
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotificationNotifyOptions(NEVER).build())
				.buildEmail();
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.fixingMessageId("<override@example.org>").withPlainText("Invoice").buildEmail();
		try (Mailer worker = mail.mailerBuilder().withTransportModeLoggingOnly(true)
				.withEmailDefaults(required).withEmailOverrides(optional).buildMailer()) {
			final MailRehearsal overridden = worker.rehearse(draft);
			assertThat(overridden.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE);
			assertThat(new String(overridden.getEmlBytes(), US_ASCII)).contains("Bcc: " + ARCHIVE);
			assertThat(overridden.getEffectiveEmail().getDeliveryStatusNotification().getNotifyOptions()).containsExactly(NEVER);
			assertThat(overridden.getDeliveryEnvelope().isDeliveryStatusNotificationRequired()).isFalse();
		}
	}

	private Email approvedTemplate() {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE,
				"simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load());
		return company.emailBuilder().startingBlank().buildEmailCompletedWithDefaultsAndOverrides();
	}

	@Test
	void aNewsDestinationCannotBecomeAnExtraSmtpMailbox() throws Exception {
		final var draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER)
				.withHeader("Newsgroups", "not-a-recipient@example.org").withPlainText("Invoice");
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final MailRehearsal preview = mailer.rehearse(draft.buildEmail());
			for (MailRehearsal snapshot : List.of(preview, roundTrip(preview))) {
				assertThat(snapshot.getEnvelopeRecipients()).containsExactly(BUYER, "not-a-recipient@example.org");
				assertThatThrownBy(() -> mail.integration().finalizeForQueue(snapshot))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("withOverrideReceivers");
				assertThatThrownBy(snapshot::getDeliveryEnvelope).isInstanceOf(IllegalArgumentException.class);
			}
			final Email explicit = draft.withOverrideReceivers(mail.recipientBuilder().to(BUYER)).buildEmail();
			assertThat(mail.integration().finalizeForQueue(mailer, explicit).getDeliveryEnvelope().getRecipients())
					.extracting(Recipient::getAddress).containsExactly(BUYER);
		}
	}

	@Test
	void theArchiveStaysOutOfStagedAttachmentsAndUntouchedCopies() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org").to(BUYER)
				.withPlainText("Invoice").withAttachment("invoice.txt", "Paid".getBytes(US_ASCII), "text/plain").buildEmail();
		try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final byte[] exported = mail.converter().fromEmail(draft).withEmailGovernance(mailer.getEmailGovernance()).toEmlBytes();
			assertThat(new String(exported, US_ASCII)).contains("invoice.txt").doesNotContain("Bcc:", ARCHIVE);
			final var copy = mail.emailBuilder().copying(roundTrip(mailer.rehearse(draft).getEffectiveEmail()));
			final Email copied = copy.buildEmail();
			assertThat(mail.converter().fromEmail(copied).toEml()).doesNotContain("Bcc:", ARCHIVE);
			assertThat(copied.getBccRecipients()).extracting(Recipient::getAddress).containsExactly(ARCHIVE);
			final Email replaced = copy.clearRecipients().to(BUYER).bcc(ARCHIVE).buildEmail();
			assertThat(mail.converter().fromEmail(replaced).toEml()).contains("Bcc: " + ARCHIVE);
			assertThat(new String(mailer.rehearse(replaced).getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", ARCHIVE);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void aLockedArchiveCopyCanBeFinalizedWithoutExposingTheArchiveAddress(final boolean override) throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE,
				"simplejavamail.defaults.bcc.name", "Company archive")).load());
		final var draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER).withPlainText("Invoice");
		if (override) {
			draft.withOverrideReceivers(new Recipient(null, "alternate@example.org", null, null));
		}
		try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final MailRehearsal rehearsal = mailer.rehearse(draft.buildEmail());
			assertThat(rehearsal.getEffectiveEmail().getBccRecipients()).extracting(Recipient::getName).containsExactly("Company archive");
			assertThat(rehearsal.getEnvelopeRecipients()).containsExactly(override ? "alternate@example.org" : BUYER, ARCHIVE);
			assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).doesNotContain("Bcc:", ARCHIVE, "Company archive");
			final Email saved = mail.integration().finalizeForQueue(rehearsal);
			assertThat(mailer.rehearse(saved).getEnvelopeRecipients()).isEqualTo(rehearsal.getEnvelopeRecipients());
			assertThat(mail.converter().fromEmail(saved).toEmlBytes()).startsWith(rehearsal.getEmlBytes());
		}
	}

	@Test
	void aSeparateDisplayNameLockMustStillBeHonoredWhenSendingExactMail() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE,
				"simplejavamail.locked.defaults.bcc.name", "Company archive")).load());
		final Email draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER).withPlainText("Invoice").buildEmail();
		try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final Email saved = mail.integration().finalizeForQueue(mailer, draft);
			assertThatThrownBy(() -> mailer.rehearse(saved)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("locked.defaults.bcc.name");
		}
	}

	@Test
	void aLockedArchiveCopyCannotHideAnotherBccOrRewriteExactContent() throws Exception {
		final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
				"simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
		final Email mixed = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER)
				.bcc("other@example.org").withPlainText("Invoice").buildEmail();
		final byte[] unsafe = ("From: sender@example.org\r\nBcc: " + ARCHIVE + "\r\n\r\nInvoice\r\n").getBytes(US_ASCII);
		final Email exact = mail.emailBuilder().startingFromExactEml(unsafe).withEnvelopeRecipients(BUYER).buildEmail();
		try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final MailRehearsal rehearsal = mailer.rehearse(mixed);
			assertThat(rehearsal.getEnvelopeRecipients()).containsExactly(BUYER, "other@example.org", ARCHIVE);
			assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).contains("Bcc: other@example.org").doesNotContain(ARCHIVE);
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(rehearsal))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Bcc");
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(mailer, exact))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Bcc");
			assertThat(mailer.rehearse(exact).getEmlBytes()).containsExactly(unsafe);
		}
	}

	@Test
	void preservesEachOccurrenceAndItsOwnNotificationPreferenceAcrossStorage() throws Exception {
		final Recipient cc = new Recipient("Second", BUYER, CC, null, List.of(NEVER));
		final Recipient to = new Recipient("First", BUYER, TO, null, List.of(FAILURE));
		final var options = SmtpDeliveryOptions.builder().withDeliveryStatusNotification(HEADERS_ONLY, FAILURE)
				.fixingEnvelopeId("invoice-42").withTlsRequiredForOnwardDelivery().withSendingToAcceptedRecipients(false).build();
		final Email defaults = mail.emailBuilder().startingBlank().withBounceTo("returns@example.org").withSmtpDeliveryOptions(options).buildEmail();
		final Email draft = mail.emailBuilder().startingBlank().from("billing@example.org")
				.withRecipients(cc, to).withPlainText("Invoice").buildEmail();
		final MailRehearsal rehearsal;
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).withEmailDefaults(defaults).buildMailer()) {
			rehearsal = roundTrip(mailer.rehearse(draft));
		}
		assertThat(rehearsal.getEnvelopeRecipients()).containsExactly(BUYER, BUYER);
		assertThat(rehearsal.getDeliveryEnvelope()).isSameAs(rehearsal.getDeliveryEnvelope());
		final List<Recipient> recipients = rehearsal.getDeliveryEnvelope().getRecipients();
		assertThat(recipients).extracting(Recipient::getAddress).containsExactly(BUYER, BUYER);
		assertThat(recipients).extracting(Recipient::getName).containsOnlyNulls();
		assertThat(recipients).extracting(Recipient::getType).containsOnlyNulls();
		assertThat(recipients.get(0).getDeliveryStatusNotificationNotifyOptions()).containsExactly(FAILURE);
		assertThat(recipients.get(1).getDeliveryStatusNotificationNotifyOptions()).containsExactly(NEVER);
		assertThatThrownBy(recipients::clear).isInstanceOf(UnsupportedOperationException.class);

		final Email frozen = roundTrip(mail.integration().finalizeForQueue(rehearsal));
		assertThat(draft.getDeliveryEnvelope()).isNull();
		final SmtpDeliveryEnvelope envelope = roundTrip(frozen.getDeliveryEnvelope());
		assertThat(envelope).isEqualTo(rehearsal.getDeliveryEnvelope());
		assertThat(envelope.getSender()).isEqualTo("returns@example.org");
		assertThat(envelope.getRecipients()).containsExactlyElementsOf(recipients);
		assertThat(envelope.getSmtpDeliveryOptions()).isEqualTo(options);
		assertThat(envelope.isDeliveryStatusNotificationRequired()).isFalse();
		assertThatThrownBy(() -> envelope.getRecipients().clear()).isInstanceOf(UnsupportedOperationException.class);
		assertThat(envelope.toString()).doesNotContain(BUYER, "returns@example.org", "invoice-42");
		final byte[] content = mail.converter().fromEmail(frozen).toEmlBytes();
		final Email restored = mail.integration().preparerForExactEml((byte[] bytes) -> bytes, ignored -> envelope).prepare(content);
		assertThat(mail.converter().fromEmail(restored).toEmlBytes()).isEqualTo(content);
		assertThat(restored.getDeliveryEnvelope()).isEqualTo(envelope);
		assertThat(frozen.getId()).isEqualTo(rehearsal.getEmailId());
		assertThat(frozen.getBounceToRecipient().getAddress()).isEqualTo("returns@example.org");
		assertThat(frozen.getOverrideReceivers()).containsExactlyElementsOf(recipients);
		assertThat(frozen.getDeliveryStatusNotification()).isEqualTo(options.getDeliveryStatusNotification());
		assertThat(frozen.isTlsRequiredForOnwardDelivery()).isTrue();
		assertThat(frozen.getSendingToAcceptedRecipients()).isFalse();
		assertThat(draft.getSendingToAcceptedRecipients()).isNull();
	}

	@Test
	void reconstructsAnEnvelopeFromIndependentStorageAndReplacesAllThePreviousChoices() throws Exception {
		final List<Recipient> recipients = new ArrayList<>();
		recipients.add(new Recipient("Name", BUYER, TO, null, List.of(FAILURE)));
		final var requests = SmtpDeliveryOptions.builder().withDeliveryStatusNotificationNotifyOptions(FAILURE)
				.withSendingToAcceptedRecipients(true).build();
		final var choices = SmtpDeliveryEnvelope.builder().withSender(ARCHIVE).withRecipients(recipients)
				.withSmtpDeliveryOptions(requests).withDeliveryStatusNotificationRequired(true);
		recipients.clear();
		final SmtpDeliveryEnvelope envelope = choices.build();
		assertThat(envelope.getRecipients()).extracting(Recipient::getName).containsOnlyNulls();
		assertThat(envelope.getRecipients()).extracting(Recipient::getType).containsOnlyNulls();
		assertThatThrownBy(() -> choices.withRecipients(null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> choices.withSender(null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> choices.withSmtpDeliveryOptions(null)).isInstanceOf(NullPointerException.class);
		assertThat(choices.build()).isEqualTo(envelope);
		assertThatThrownBy(() -> choices.clearSmtpDeliveryOptions().build()).isInstanceOf(IllegalArgumentException.class);
		final SmtpDeliveryEnvelope minimal = choices.clearDeliveryStatusNotificationRequired().clearSender().build();
		assertThat(minimal.getSender()).isNull();
		assertThat(minimal.getSmtpDeliveryOptions().getSendingToAcceptedRecipients()).isNull();
		assertThat(minimal.isDeliveryStatusNotificationRequired()).isFalse();
		assertThat(envelope.isDeliveryStatusNotificationRequired()).isTrue();
		assertThat(envelope.getSmtpDeliveryOptions().getSendingToAcceptedRecipients()).isTrue();
		assertThat(choices.clearRecipients().getRecipients()).isEmpty();
		final byte[] source = "From: sender@example.org\r\n\r\nContent\r\n".getBytes(US_ASCII);
		final var exact = mail.emailBuilder().startingFromExactEml(source).withEnvelopeRecipients("old@example.org")
				.withDeliveryEnvelope(envelope);
		assertThat(exact.getDeliveryEnvelope()).isEqualTo(envelope);
		assertThatThrownBy(() -> exact.withDeliveryEnvelope(null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(exact::useConfiguredSmtpDeliveryOptions).isInstanceOf(IllegalArgumentException.class);
		final var invalid = envelope.toBuilder().withRecipients(List.of(new Recipient(null, "group:;", null, null))).build();
		assertThatThrownBy(() -> exact.withDeliveryEnvelope(invalid)).isInstanceOf(IllegalArgumentException.class);
		assertThat(exact.getDeliveryEnvelope()).isEqualTo(envelope);
		assertThat(exact.buildEmail().getDeliveryEnvelope()).isEqualTo(envelope);
		assertThat(exact.withDeliveryEnvelope(minimal).buildEmail().getDeliveryEnvelope()).isEqualTo(minimal);
		assertThat(exact.clearDeliveryEnvelope().getDeliveryEnvelope()).isNull();
		assertThatThrownBy(exact::buildEmail).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void onlyALibraryRehearsalCanVouchForItsFinalSize() {
		final MailRehearsal external = org.mockito.Mockito.mock(MailRehearsal.class);
		org.mockito.Mockito.when(external.isFullRehearsal()).thenReturn(true);
		assertThatThrownBy(() -> mail.integration().finalizeForQueue(external)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("mailer.rehearse(email)");
	}

	@Test
	void oldRehearsalsWithoutASizePolicyCanOnlyBeFinalizedAtTheirOriginalSize() throws Exception {
		final Email draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER).withPlainText("Invoice").buildEmail();
		final String original = "From: sender@example.org\r\nTo: " + BUYER + "\r\n\r\nInvoice";
		final var legacy = MailRehearsalImpl.builder().effectiveEmail(draft).fullRehearsal(true)
				.envelopeRecipients(List.of(BUYER));
		final var details = MailRehearsalImpl.class.getDeclaredField("envelopeRecipientDetails");
		details.setAccessible(true);
		final MailRehearsal shorter = legacy.emlBytes(original.getBytes(US_ASCII)).build();
		details.set(shorter, null);
		final MailRehearsal restored = roundTrip(shorter);
		assertThat(restored.getDeliveryEnvelope().getRecipients()).extracting(Recipient::getAddress).containsExactly(BUYER);
		assertThatThrownBy(() -> mail.integration().finalizeForQueue(restored)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("size limit").hasMessageContaining("mailer.rehearse(email)");
		assertThatThrownBy(() -> mail.integration().finalizeForQueue(roundTrip(restored)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("size limit");
		final MailRehearsal complete = legacy.emlBytes((original + "\r\n").getBytes(US_ASCII)).build();
		details.set(complete, null);
		assertThat(mail.integration().finalizeForQueue(roundTrip(complete)).getOverrideReceivers())
				.extracting(Recipient::getAddress).containsExactly(BUYER);
	}

	@Test
	void aWorkerDoesNotReadTheOriginalAttachmentOrReapplyAnotherMailersTemplate() throws Exception {
		final AtomicInteger reads = new AtomicInteger();
		final var attachment = new jakarta.mail.util.ByteArrayDataSource("Invoice".getBytes(US_ASCII), "text/plain") {
			@Override
			public java.io.InputStream getInputStream() throws java.io.IOException {
				reads.incrementAndGet();
				return super.getInputStream();
			}
		};
		final Email draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER)
				.withSubject("Original").withPlainText("Invoice").withAttachment("invoice.txt", attachment)
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build()).buildEmail();
		final MailRehearsal rehearsal;
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			rehearsal = mailer.rehearse(draft);
		}
		final int readsBeforeQueue = reads.get();
		assertThat(readsBeforeQueue).isPositive();
		final Email frozen = mail.integration().finalizeForQueue(rehearsal);
		final Email overrides = mail.emailBuilder().startingBlank().withSubject("Other route")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(false).build()).buildEmail();
		try (Mailer other = mail.mailerBuilder().withTransportModeLoggingOnly(true).withEmailOverrides(overrides).buildMailer()) {
			final var later = other.rehearse(frozen);
			assertThat(later.getEffectiveEmail().getSubject()).isEqualTo("Original");
			assertThat(later.getEffectiveEmail().getSendingToAcceptedRecipients()).isTrue();
			assertThat(later.getEmlBytes()).isEqualTo(mail.converter().fromEmail(frozen).toEmlBytes());
		}
		assertThat(reads).hasValue(readsBeforeQueue);
	}

	@Test
	void preservesAnExactSourceAndItsDistinctEnvelopeWithoutInventingASenderOrAnId() throws Exception {
		final byte[] source = ("From: sender@example.org\r\nTo: buyer@example.org\r\n\r\nBcc: just body text\r\n").getBytes(US_ASCII);
		final Email draft = mail.emailBuilder().startingFromExactEml(source).withEnvelopeRecipients(ARCHIVE, BUYER, ARCHIVE).buildEmail();
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final Email frozen = mail.integration().finalizeForQueue(mailer, draft);
			assertThat(frozen.getId()).isNull();
			assertThat(frozen.getBounceToRecipient()).isNull();
			assertThat(frozen.getSendingToAcceptedRecipients()).isNull();
			assertThat(mailer.rehearse(frozen).getEmlBytes()).isEqualTo(source);
			assertThat(mailer.rehearse(frozen).getEnvelopeRecipients()).containsExactly(ARCHIVE, BUYER, ARCHIVE);
		}
	}

	@Test
	void addsOnlyTheMissingFinalLineEndingAndChecksTheSizeOfTheResult() throws Exception {
		final Email draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER)
				.fixingSentDate(Instant.EPOCH).fixingMessageId("<fixed@example.org>").withPlainText("Invoice").buildEmail();
		final MailRehearsal rehearsal;
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			rehearsal = mailer.rehearse(draft);
		}
		final Email frozen = mail.integration().finalizeForQueue(rehearsal);
		assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).endsWith("Invoice");
		assertThat(new String(mail.converter().fromEmail(frozen).toEmlBytes(), US_ASCII))
				.isEqualTo(new String(rehearsal.getEmlBytes(), US_ASCII) + "\r\n");
		final int limit = Math.toIntExact(rehearsal.getEncodedSize());
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true)
				.withValidationConfig(ValidationConfig.builder().withMaximumEmailSize(limit).build()).buildMailer()) {
			final MailRehearsal atLimit = mailer.rehearse(draft);
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(atLimit)).isInstanceOf(EmailTooBigException.class);
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(roundTrip(atLimit))).isInstanceOf(EmailTooBigException.class);
		}
	}

	@Test
	void refusesAPreviewEvenWhenTheBytesLookReady() throws Exception {
		final Email draft = mail.emailBuilder().startingBlank().from("sender@example.org").to(BUYER).withPlainText("Invoice\r\n").buildEmail();
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			final MailRehearsal preview = mailer.rehearse(draft, false);
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(preview)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("rehearse(email)");
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"bCc", "Resent-Bcc", "Content-Length"})
	void refusesUnsafeHeadersWithoutChangingOrdinaryExactImport(final String header) throws Exception {
		final byte[] source = ("From: sender@example.org\r\n" + header + ": hidden@example.org\r\n\r\nInvoice\r\n").getBytes(US_ASCII);
		final Email exact = mail.emailBuilder().startingFromExactEml(source).withEnvelopeRecipients(BUYER).buildEmail();
		try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
			assertThatThrownBy(() -> mail.integration().finalizeForQueue(mailer, exact)).isInstanceOf(IllegalArgumentException.class)
					.hasMessageMatching("(?i).*" + header + ".*").hasMessageNotContaining("hidden@example.org");
			assertThat(mailer.rehearse(exact).getEmlBytes()).isEqualTo(source);
		}
	}

	@SuppressWarnings("unchecked")
	private static <T> T roundTrip(final T value) throws Exception {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
			output.writeObject(value);
		}
		try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			return (T) input.readObject();
		}
	}
}
