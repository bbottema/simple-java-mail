package org.simplejavamail.email.internal;

import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption;
import org.simplejavamail.converter.EmailConverter;
import testutil.ConfigLoaderTestHelper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExactEmailBuilderTest {

	private static final byte[] EXACT_EML = ("Message-ID: <exact-713@simplejavamail.org>\r\n"
			+ "From: visible-sender@example.org\r\n"
			+ "Return-Path: <historical-envelope-sender@example.org>\r\n"
			+ "To: visible@example.org\r\n"
			+ "Bcc: visible-hidden@example.org\r\n"
			+ "Subject: Exact EML\r\n"
			+ "X-Folded: first\r\n"
			+ " second\r\n"
			+ "Content-Length: 6\r\n"
			+ "Content-Type: text/plain; charset=us-ascii\r\n"
			+ "\r\n"
			+ "body\r\n").getBytes(StandardCharsets.US_ASCII);

	private SimpleJavaMail simpleJavaMail;

	@BeforeEach
	void setUp() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
	}

	@Test
	void exactEmlRemainsAuthoritativeWhileNormalEmailGettersRemainAvailable() {
		final Email email = exactEmail(EXACT_EML);

		assertThat(email.getId()).isEqualTo("<exact-713@simplejavamail.org>");
		assertThat(email.getSubject()).isEqualTo("Exact EML");
		assertThat(email.getFromRecipient()).extracting(Recipient::getAddress)
				.isEqualTo("visible-sender@example.org");
		assertThat(email.getRecipients()).extracting(Recipient::getAddress)
				.containsExactly("visible@example.org", "visible-hidden@example.org");
		assertThat(email.getOverrideReceivers()).extracting(Recipient::getAddress)
				.containsExactly("first@example.org", "second@example.org");
		assertThat(email.getBounceToRecipient()).isNull();
		assertThat(EmailConverter.emailToEMLByteArray(email)).containsExactly(EXACT_EML);
		assertThat(((InternalEmail) email).isExactEml()).isTrue();
	}

	@Test
	void inputBytesAreCopiedBeforeTheBuilderIsReturned() {
		final byte[] mutableInput = EXACT_EML.clone();
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder()
				.startingFromExactEml(mutableInput)
				.withEnvelopeRecipients("recipient@example.org");

		Arrays.fill(mutableInput, (byte) 'x');

		assertThat(EmailConverter.emailToEMLByteArray(builder.buildEmail())).containsExactly(EXACT_EML);
	}

	@Test
	void requireTlsIsExactEnvelopeMetadataAndCanBeCleared() {
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("recipient@example.org");
		assertThat(builder.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()).isFalse();
		builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().withTlsRequiredForOnwardDelivery().build());
		assertThat(builder.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()).isTrue();

		final Email required = builder.buildEmail();
		assertThat(required.isTlsRequiredForOnwardDelivery()).isTrue();
		assertThat(EmailConverter.emailToEMLByteArray(required)).containsExactly(EXACT_EML);

		final Email cleared = builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().clearTlsRequiredForOnwardDelivery().build()).buildEmail();
		assertThat(builder.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()).isFalse();
		assertThat(cleared.isTlsRequiredForOnwardDelivery()).isFalse();
		assertThat(EmailConverter.emailToEMLByteArray(cleared)).containsExactly(EXACT_EML);
	}

	@Test
	void inputStreamIsConsumedImmediatelyWithoutBeingClosed() {
		final OwnershipTrackingInputStream input = new OwnershipTrackingInputStream(EXACT_EML);
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder()
				.startingFromExactEml(input);

		assertThat(input.available()).isZero();
		assertThat(input.closed).isFalse();
		assertThat(EmailConverter.emailToEMLByteArray(
				builder.withEnvelopeRecipients("recipient@example.org").buildEmail())).containsExactly(EXACT_EML);
	}

	@Test
	void envelopeConfigurationAppendsRecipientsAndReplacesSender() {
		final Email email = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("First <first@example.org>")
				.withEnvelopeRecipients(Arrays.asList("second@example.org", "first@example.org", "Third <third@example.org>"))
				.withEnvelopeSender("old-bounce@example.org")
				.withEnvelopeSender("New Bounce <new-bounce@example.org>")
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotificationNotifyOptions(NotifyOption.FAILURE, NotifyOption.DELAY).withDeliveryStatusNotificationReturnOption(ReturnOption.HEADERS_ONLY).build())
				.buildEmail();

		assertThat(email.getOverrideReceivers()).extracting(Recipient::getAddress)
				.containsExactly("first@example.org", "second@example.org", "first@example.org", "third@example.org");
		assertThat(email.getBounceToRecipient().getAddress()).isEqualTo("new-bounce@example.org");
		assertThat(email.getDeliveryStatusNotification().getNotifyOptions())
				.containsExactly(DeliveryStatusNotification.NotifyOption.FAILURE, DeliveryStatusNotification.NotifyOption.DELAY);
		assertThat(email.getDeliveryStatusNotification().getReturnOption())
				.isEqualTo(DeliveryStatusNotification.ReturnOption.HEADERS_ONLY);
	}

	@Test
	void typedNotificationChoicesReplacePreferencesAndPreserveIdentifierAndBytes() {
		final NotifyOption[] options = {NotifyOption.FAILURE, NotifyOption.DELAY};
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("recipient@example.org")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().fixingEnvelopeId("typed-exact").withDeliveryStatusNotificationNotifyOptions(NotifyOption.SUCCESS).withDeliveryStatusNotificationReturnOption(ReturnOption.FULL_MESSAGE).withDeliveryStatusNotificationNotifyOptions(options).withDeliveryStatusNotificationReturnOption(ReturnOption.HEADERS_ONLY).build());
		options[0] = NotifyOption.NEVER;

		final Email email = builder.buildEmail();
		assertThat(email.getDeliveryStatusNotification().getNotifyOptions()).containsExactly(NotifyOption.FAILURE, NotifyOption.DELAY);
		assertThat(email.getDeliveryStatusNotification().getReturnOption()).isEqualTo(ReturnOption.HEADERS_ONLY);
		assertThat(email.getDeliveryStatusNotification().getEnvelopeId()).isEqualTo("typed-exact");
		assertThat(EmailConverter.emailToEMLByteArray(email)).containsExactly(EXACT_EML);
	}

	@Test
	void typedExactPreferencesKeepNeverDistinctFromNoSharedPreference() {
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("recipient@example.org")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotificationReturnOption(ReturnOption.HEADERS_ONLY).withDeliveryStatusNotificationNotifyOptions(NotifyOption.NEVER).build());
		assertThat(builder.buildEmail().getDeliveryStatusNotification().getNotifyOptions()).containsExactly(NotifyOption.NEVER);
		assertThat(builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().withDeliveryStatusNotificationNotifyOptions().build()).buildEmail().getDeliveryStatusNotification().getNotifyOptions()).isEmpty();
		assertThatThrownBy(() -> builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().withDeliveryStatusNotificationNotifyOptions(NotifyOption.NEVER, NotifyOption.FAILURE).build()).buildEmail())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("NEVER");
	}

	@Test
	void exactBuilderRejectsNullGroupAndInvalidSharedNotificationRequests() {
		final ExactEmailBuilder builder = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("recipient@example.org");
		assertThatThrownBy(() -> builder.withSmtpDeliveryOptions(null))
				.isInstanceOf(NullPointerException.class).hasMessageContaining("config");
		assertThatThrownBy(() -> builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().withDeliveryStatusNotificationNotifyOptions().build()).buildEmail())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("At least one");
		assertThatThrownBy(() -> builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().withDeliveryStatusNotificationNotifyOptions(NotifyOption.FAILURE, null).build()).buildEmail())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("null");
	}

	@Test
	void exactEmlRejectsMissingInputBeforeReturningABuilder() {
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml((byte[]) null))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("emlBytes");
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(new byte[0]))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("emlBytes");
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml((InputStream) null))
				.isInstanceOf(NullPointerException.class)
				.hasMessageContaining("emlInputStream");
	}

	@Test
	void exactEmlRequiresExplicitSingleMailboxEnvelopeRecipients() {
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML).buildEmail())
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("envelopeRecipients");
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("one@example.org, two@example.org"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("exactly one mailbox");
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("recipient@example.org")
				.withEnvelopeSender("one@example.org, two@example.org"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("exactly one mailbox");
	}

	@Test
	void quotedEnvelopeNamesDoNotChangeAuthoritativeBytesAndGroupsStillFail() {
		final Email email = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("\"Support @ Acme, Europe\" <support@example.org>", "audit@example.org", "support@example.org")
				.buildEmail();
		assertThat(email.getOverrideReceivers()).extracting(Recipient::getAddress)
				.containsExactly("support@example.org", "audit@example.org", "support@example.org");
		assertThat(EmailConverter.emailToEMLByteArray(email)).containsExactly(EXACT_EML);
		for (String source : new String[]{"Team:alice@example.org,bob@example.org;", "Undisclosed:;",
				"alice@example.org;bob@example.org", "evil@example.org\r\nBcc: victim@example.org"}) {
			assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML).withEnvelopeRecipients(source))
					.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void exactEmlRequiresCanonicalCrlfAndTerminalCrlf() {
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(
				"Subject: bare LF\n\nbody\n".getBytes(StandardCharsets.US_ASCII)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("bare LF");
		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(
				"Subject: no terminal CRLF\r\n\r\nbody".getBytes(StandardCharsets.US_ASCII)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("end with CRLF");
	}

	@Test
	void exactEmlMustBeParseableBeforeTheBuilderIsReturned() {
		final byte[] malformedMultipart = ("Content-Type: multipart/mixed; boundary=missing\r\n"
				+ "\r\n"
				+ "body without the declared MIME boundary\r\n").getBytes(StandardCharsets.US_ASCII);

		assertThatThrownBy(() -> simpleJavaMail.emailBuilder().startingFromExactEml(malformedMultipart))
				.hasMessage("Unable to parse exact EML");
	}

	@Test
	void absentMessageIdRemainsAbsent() throws Exception {
		final byte[] emlWithoutMessageId = "Subject: no identifier\r\n\r\nbody\r\n"
				.getBytes(StandardCharsets.US_ASCII);
		final Email email = exactEmail(emlWithoutMessageId);

		assertThat(email.getId()).isNull();
		assertThat(EmailConverter.emailToMimeMessage(email).getMessageID()).isNull();
		assertThat(EmailConverter.emailToEMLByteArray(email)).containsExactly(emlWithoutMessageId);
	}

	@Test
	void copyingAnExactEmailIntentionallyCreatesAComposedEmail() {
		final Email exactEmail = simpleJavaMail.emailBuilder().startingFromExactEml(EXACT_EML)
				.withEnvelopeRecipients("first@example.org", "second@example.org")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withTlsRequiredForOnwardDelivery().build())
				.buildEmail();
		final Email copiedEmail = simpleJavaMail.emailBuilder().copying(exactEmail).buildEmail();

		assertThat(((InternalEmail) copiedEmail).isExactEml()).isFalse();
		assertThat(copiedEmail.isTlsRequiredForOnwardDelivery()).isTrue();
		assertThat(EmailConverter.emailToEMLByteArray(copiedEmail)).isNotEqualTo(EXACT_EML);
	}

	@Test
	void exactSourceParticipatesInSerializationAndEquality() throws Exception {
		final Email first = exactEmail(EXACT_EML);
		final Email same = exactEmail(EXACT_EML);
		final byte[] differentlyFolded = new String(EXACT_EML, StandardCharsets.US_ASCII)
				.replace("X-Folded: first\r\n second", "X-Folded: first second")
				.getBytes(StandardCharsets.US_ASCII);
		final Email different = exactEmail(differentlyFolded);

		assertThat(first).isEqualTo(same).isNotEqualTo(different);
		final Email restored = roundTrip(first);
		assertThat(restored).isEqualTo(first).isInstanceOf(InternalEmail.class);
		assertThat(((InternalEmail) restored).isExactEml()).isTrue();
		assertThatThrownBy(() -> restored.getOverrideReceivers().clear()).isInstanceOf(UnsupportedOperationException.class);
		assertThat(EmailConverter.emailToEMLByteArray(restored)).containsExactly(EXACT_EML);
	}

	private Email exactEmail(final byte[] emlBytes) {
		return simpleJavaMail.emailBuilder().startingFromExactEml(emlBytes)
				.withEnvelopeRecipients("first@example.org", "second@example.org")
				.buildEmail();
	}

	private static Email roundTrip(final Email email) throws Exception {
		final ByteArrayOutputStream serialized = new ByteArrayOutputStream();
		try (ObjectOutputStream output = new ObjectOutputStream(serialized)) {
			output.writeObject(email);
		}
		try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(serialized.toByteArray()))) {
			return (Email) input.readObject();
		}
	}

	private static final class OwnershipTrackingInputStream extends ByteArrayInputStream {
		private boolean closed;

		private OwnershipTrackingInputStream(final byte[] bytes) {
			super(bytes);
		}

		@Override
		public void close() throws IOException {
			closed = true;
			super.close();
		}
	}
}
