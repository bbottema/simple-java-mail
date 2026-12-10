package org.simplejavamail.converter;

import jakarta.mail.Header;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.converter.EmailConversionResult;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailProblem;
import org.simplejavamail.api.email.EmailSourceHeader;
import org.simplejavamail.api.email.SignatureVerification;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.mailer.MailSuspiciousCRLFValueException;
import org.simplejavamail.mailer.MailerHelper;
import testutil.ConfigLoaderTestHelper;

import java.io.ByteArrayInputStream;
import java.io.UnsupportedEncodingException;
import java.util.Enumeration;
import java.util.Properties;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.util.TestDataHelper.loadPkcs12KeyStore;

class HeaderDecodingRecoveryTest {

	private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
	private static final String UNDECODABLE = "=?X-NO-SUCH-CHARSET?Q?hello?=";
	private static final String PARTLY_DECODABLE = "=?UTF-8?Q?Known?= " + UNDECODABLE;
	private static final String ROOT = "From: sender@example.org\r\nTo: reader@example.org\r\nSubject: Readable message\r\n";

	@ParameterizedTest
	// HeaderScope's parent-present matrix retains all seven import routes; this case owns generic decoding recovery.
	@EnumSource(value = ImportRoute.class, names = "FLUENT_EML_EAGER")
	void retainsTheCompleteOriginalGenericValueAndReadableNeighbors(final ImportRoute route) throws Exception {
		final Email imported = convert(route, multipart("X-Legacy: " + PARTLY_DECODABLE + "\r\n"
				+ "X-Decoded: =?UTF-8?Q?caf=C3=A9?=\r\nX-Neighbor: unchanged\r\n"
				+ "Disposition-Notification-To: Receipts <receipts@example.org>\r\n"));

		assertThat(imported.getHeaders().get("X-Legacy")).containsExactly(PARTLY_DECODABLE);
		assertThat(imported.getHeaders().get("X-Decoded")).containsExactly("caf\u00e9");
		assertThat(imported.getHeaders().get("X-Neighbor")).containsExactly("unchanged");
		assertThat(imported.getSubject()).isEqualTo("Readable message");
		assertThat(imported.getPlainText()).isEqualTo("Readable body");
		assertThat(imported.getFromRecipient().getAddress()).isEqualTo("sender@example.org");
		assertThat(imported.getRecipients()).extracting("address").containsExactly("reader@example.org");
		assertThat(imported.getDispositionNotificationToRecipients()).extracting("address").containsExactly("receipts@example.org");
		assertThat(imported.getUseDispositionNotificationTo()).isTrue();
		assertThat(imported.getAttachments()).hasSize(1);
		assertThat(imported.getAttachments().get(0).readAllBytes()).isEqualTo("payload".getBytes(UTF_8));
	}

	@Test
	void safelyUnfoldedRecoveryCanBeRenderedValidatedAndRehearsed() throws Exception {
		final String expectedSpace = UNDECODABLE + " neighboring text";
		final String expectedTab = UNDECODABLE + "\tsecond text";
		final Email imported = MAIL.converter().fromEml(multipart("X-Folded-Space: " + UNDECODABLE + "\r\n neighboring text\r\n"
				+ "X-Folded-Tab: " + UNDECODABLE + "\r\n\tsecond text\r\n")).toEmail();

		assertUnfoldedHeaders(imported, expectedSpace, expectedTab);
		assertThatNoException().isThrownBy(() -> MailerHelper.validate(imported));
		final MimeMessage mime = MAIL.converter().fromEmail(imported).toMimeMessage();
		assertThat(mime.getHeader("X-Folded-Space")).containsExactly(expectedSpace);
		assertThat(mime.getHeader("X-Folded-Tab")).containsExactly(expectedTab);
		try (Mailer mailer = MAIL.mailerBuilder().withSMTPServer("unused.example.org", 25).buildMailer()) {
			final byte[] rendered = mailer.rehearse(imported).getEmlBytes();
			assertUnfoldedHeaders(MAIL.converter().fromEml(rendered).toEmail(), expectedSpace, expectedTab);
		}
	}

	private static void assertUnfoldedHeaders(final Email email, final String space, final String tab) {
		assertThat(email.getHeaders().get("X-Folded-Space")).containsExactly(space);
		assertThat(email.getHeaders().get("X-Folded-Tab")).containsExactly(tab);
	}

	@Test
	void exactInspectionRecoveryDoesNotChangeTheAuthoritativeFoldedBytes() throws Exception {
		final byte[] original = multipart("Bcc: hidden@example.org\r\n"
				+ "X-Legacy: " + UNDECODABLE + "\r\n\tunchanged source folding\r\n").getBytes(UTF_8);
		final Email exact = MAIL.emailBuilder().startingFromExactEml(original).withEnvelopeRecipients("reader@example.org").buildEmail();

		assertThat(exact.getHeaders().get("X-Legacy")).containsExactly(UNDECODABLE + "\tunchanged source folding");
		final EmailConversionResult<byte[]> result = MAIL.converter().fromEmail(exact).toEmlBytesResult();
		assertThat(result.hasValue()).isTrue();
		assertThat(result.getValue()).isEqualTo(original);
		assertThat(result.getProblems()).isEmpty();
		try (Mailer mailer = MAIL.mailerBuilder().withSMTPServer("unused.example.org", 25).buildMailer()) {
			assertThat(mailer.rehearse(exact).getEmlBytes()).isEqualTo(original);
		}
	}

	@Test
	void signedImportKeepsTheVerifiedProtectedRepresentation() throws Exception {
		final Session session = Session.getInstance(new Properties());
		final MimeMessage plain = mimeMessage(multipart("X-Legacy: " + UNDECODABLE + "\r\n"));
		final Email sender = MAIL.emailBuilder().startingBlank().from("sender@example.org").to("reader@example.org").buildEmail();
		final MimeMessage signed = ModuleLoader.loadSmimeModule().createRuntime(org.simplejavamail.config.ConfigLoader.DEFAULT_SMIME_KEY_CACHE_CAPACITY).signMessageWithSmime(session, sender, plain,
				SmimeSigningConfig.builder().pkcs12Config(loadPkcs12KeyStore()).build());
		final byte[] original = EmailConverter.mimeMessageToEMLByteArray(signed);
		final Email imported = MAIL.converter().fromEml(original).toEmail();

		assertThat(imported.getHeaders().get("X-Legacy")).containsExactly(UNDECODABLE);
		assertThat(imported.getInspection().getSmime().getSignatures()).extracting("status").containsOnly(SignatureVerification.VERIFIED);
		assertThat(imported.getInspection().getOriginalMessage().readAllBytes()).isEqualTo(original);
		assertThat(imported.getPlainText()).isEqualTo("Readable body");
	}

	@ParameterizedTest
	@ValueSource(strings = {"\rInjected", "\nInjected", "\r\nInjected", "%0AInjected"})
	void recoveryDoesNotMakeUnsafeHeaderValuesSendable(final String unsafe) throws Exception {
		final MimeMessage source = mimeMessage(multipart(""));
		source.setHeader("X-Legacy", UNDECODABLE + unsafe);
		final Email imported = MAIL.converter().fromMimeMessage(source).toEmail();

		assertThat(imported.getHeaders().get("X-Legacy")).containsExactly(UNDECODABLE + unsafe);
		assertThatThrownBy(() -> MailerHelper.validate(imported)).isInstanceOf(MailSuspiciousCRLFValueException.class)
				.hasMessageContaining("email.header.[X-Legacy]");
		try (Mailer mailer = MAIL.mailerBuilder().withSMTPServer("unused.example.org", 25).buildMailer()) {
			assertThatThrownBy(() -> mailer.rehearse(imported)).isInstanceOf(MailSuspiciousCRLFValueException.class)
					.hasMessageContaining("email.header.[X-Legacy]");
		}
	}

	@Test
	void unselectedStructuralDescriptionRemainsReadableWithoutInventingADecodeProblem() {
        final String name = "Content-Description";
        final Email email = MAIL.converter().fromEml(multipart(name + ": " + UNDECODABLE + "\r\n")).toEmail();
        assertThat(email.getPlainText()).isEqualTo("Readable body");
        assertThat(email.getHeaders().get(name)).containsExactly(UNDECODABLE);
        assertThat(email.getSourceData().getHeaders()).anySatisfy(header -> {
            assertThat(header.getName()).isEqualTo(name);
            assertThat(header.getRawValue()).isEqualTo(UNDECODABLE);
        });
        assertThat(email.getProblems()).isEmpty();
	}

    @Test
    void sourceHeadersRemainInspectableWhenTheirCharsetIsUnavailable() {
        final String subject = "=?X-NO-SUCH-CHARSET?Q?subject?=";
        final String notification = "=?X-NO-SUCH-CHARSET?Q?notification?=";
        final String returnReceipt = "=?X-NO-SUCH-CHARSET?Q?receipt?=";
        final String returnPath = "=?X-NO-SUCH-CHARSET?Q?return-path?=";
        final String messageId = "=?X-NO-SUCH-CHARSET?Q?message-id?=";
        final Email email = MAIL.converter().fromEml(multipart("Subject: " + subject + "\r\n"
                + "Disposition-Notification-To: " + notification + "\r\n"
                + "Return-Receipt-To: " + returnReceipt + "\r\n"
                + "Return-Path: " + returnPath + "\r\n"
                + "message-id: " + messageId + "\r\n")).toEmail();

        assertRawSourceHeader(email, "Subject", subject);
        assertRawSourceHeader(email, "Disposition-Notification-To", notification);
        assertRawSourceHeader(email, "Return-Receipt-To", returnReceipt);
        assertRawSourceHeader(email, "Return-Path", returnPath);
        assertRawSourceHeader(email, "message-id", messageId);
        assertThat(email.getPlainText()).isEqualTo("Readable body");
    }

    private static void assertRawSourceHeader(final Email email, final String name, final String value) {
        assertThat(email.getSourceData().getHeaders()).filteredOn(header -> header.getName().equalsIgnoreCase(name))
                .extracting(EmailSourceHeader::getRawValue).as("%s raw value", name).contains(value);
    }

	@ParameterizedTest
	@ValueSource(strings = {"attachment-description", "body-content"})
	void knownResourceAndContentDecodingFailuresLeaveInspectableEvidence(final String field) {
		final boolean attachment = field.equals("attachment-description");
		final String source = attachment
				? multipart("").replace("filename=payload.bin\r\n", "filename=payload.bin\r\nContent-Description: " + UNDECODABLE + "\r\n")
				: ROOT + "Content-Type: text/plain; charset=X-NO-SUCH-CHARSET\r\n\r\nReadable body\r\n";
		final Email email = MAIL.converter().fromEml(source).withFetchAttachmentData(true).toEmail();
        assertThat(email.getProblems()).hasSize(1);
        assertThat(email.getProblems().get(0).getSources()).isNotEmpty();
        if (attachment) {
            assertThat(email.getAttachments()).hasSize(1);
            assertThat(email.getAttachments().get(0).readAllBytes()).isEqualTo("payload".getBytes(UTF_8));
            assertThat(email.getProblems().get(0).getCode()).isEqualTo(org.simplejavamail.api.email.EmailProblem.Code.VALUE_NOT_DECODED);
        } else {
            assertThat(email.getProblems().get(0).getSources()).anySatisfy(affected -> {
                assertThat(affected).isInstanceOf(org.simplejavamail.api.email.EmailSourcePart.class);
                assertThat(((org.simplejavamail.api.email.EmailSourcePart) affected).getContent()).isNotNull();
            });
        }
        assertThat(email.getPlainText()).isEqualTo(attachment ? "Readable body" : null);
	}

    @Test
    void unsupportedEncodedWordTransferEncodingRemainsInspectable() {
        final String unsupportedTransfer = "=?UTF-8?X?hello?=";
        final String charsetThenTransfer = UNDECODABLE + " =?UTF-8?X?later?=";
        final String transferThenCharset = "=?UTF-8?X?earlier?= " + UNDECODABLE;
        final Email email = MAIL.converter().fromEml(multipart("X-Legacy: " + unsupportedTransfer + "\r\n"
                + "X-Charset-First: " + charsetThenTransfer + "\r\n"
                + "X-Transfer-First: " + transferThenCharset + "\r\n")).toEmail();

        assertThat(email.getPlainText()).isEqualTo("Readable body");
        assertThat(email.getProblems()).hasSize(3);
        assertUndecodableHeader(email, "X-Legacy", unsupportedTransfer);
        assertUndecodableHeader(email, "X-Charset-First", charsetThenTransfer);
        assertUndecodableHeader(email, "X-Transfer-First", transferThenCharset);
    }

    private static void assertUndecodableHeader(final Email email, final String name, final String value) {
        assertThat(email.getHeaders().get(name)).as("%s retained value", name).containsExactly(value);
        assertThat(email.getProblems()).filteredOn(problem -> value.equals(problem.getSourceValue())).singleElement()
                .satisfies(problem -> {
                    assertThat(problem.getCode()).isEqualTo(EmailProblem.Code.VALUE_NOT_DECODED);
                    assertThat(problem.getSourceValue()).isEqualTo(value);
                    assertThat(problem.getSources()).isNotEmpty();
                });
    }

	@Test
	void unrelatedRuntimeFailuresFromTheSourceAreNotRecoveredAsHeaderDecoding() throws Exception {
		final IllegalStateException failure = new IllegalStateException("application header failure");
		final MimeMessage source = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(multipart("").getBytes(UTF_8))) {
			@Override
			public Enumeration<Header> getAllHeaders() {
				throw failure;
			}
		};

		assertThatThrownBy(() -> MAIL.converter().fromMimeMessage(source).toEmail()).isSameAs(failure);
	}

	private static Email convert(final ImportRoute route, final String source) throws Exception {
		switch (route) {
			case STATIC_EML: return EmailConverter.emlToEmail(source);
			case FLUENT_EML_EAGER: return MAIL.converter().fromEml(source).withFetchAttachmentData(true).toEmail();
			case FLUENT_EML_LAZY: return MAIL.converter().fromEml(source).withFetchAttachmentData(false).toEmail();
			default:
				final MimeMessage message = mimeMessage(source);
				final boolean eager = route == ImportRoute.STATIC_MIME_EAGER || route == ImportRoute.FLUENT_MIME_EAGER;
				return route == ImportRoute.STATIC_MIME_EAGER || route == ImportRoute.STATIC_MIME_LAZY
						? EmailConverter.mimeMessageToEmail(message, null, eager)
						: MAIL.converter().fromMimeMessage(message).withFetchAttachmentData(eager).toEmail();
		}
	}

	private static MimeMessage mimeMessage(final String source) throws Exception {
		return new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(source.getBytes(UTF_8)));
	}

	private static String multipart(final String headers) {
		return ROOT + headers + "MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=parts\r\n\r\n"
				+ "--parts\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nReadable body\r\n"
				+ "--parts\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename=payload.bin\r\n"
				+ "Content-Transfer-Encoding: base64\r\n\r\ncGF5bG9hZA==\r\n--parts--\r\n";
	}

	private enum ImportRoute {
		STATIC_EML, FLUENT_EML_EAGER, FLUENT_EML_LAZY, STATIC_MIME_EAGER, STATIC_MIME_LAZY, FLUENT_MIME_EAGER, FLUENT_MIME_LAZY
	}
}
