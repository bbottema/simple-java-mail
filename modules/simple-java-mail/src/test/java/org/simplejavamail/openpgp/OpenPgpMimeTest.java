package org.simplejavamail.openpgp;

import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.ContentEncodingConfig;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.ByteArrayDataSource;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.bcpg.HashAlgorithmTags;
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags;
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openpgp.PGPEncryptedData;
import org.bouncycastle.openpgp.PGPKeyRingGenerator;
import org.bouncycastle.openpgp.PGPSecretKeyRing;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator;
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.api.OpenPGPKey;
import org.bouncycastle.openpgp.operator.PGPDigestCalculator;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPDigestCalculatorProviderBuilder;
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair;
import org.bouncycastle.openpgp.operator.jcajce.JcePBESecretKeyEncryptorBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.pgpainless.PGPainless;
import org.pgpainless.algorithm.KeyFlag;
import org.pgpainless.key.generation.KeySpecBuilder;
import org.pgpainless.key.generation.type.rsa.RSA;
import org.pgpainless.key.generation.type.rsa.RsaLength;
import org.pgpainless.util.Passphrase;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.CalendarMethod;
import org.simplejavamail.api.email.ContentTransferEncoding;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.DecryptionStatus;
import org.simplejavamail.api.email.EncryptionStatus;
import org.simplejavamail.api.email.EmailProblem;
import org.simplejavamail.api.converter.config.ImportLimitsConfig;
import org.simplejavamail.api.email.SignatureStatus;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.OpenPgpEncryptionConfig;
import org.simplejavamail.api.email.config.OpenPgpReceiveConfig;
import org.simplejavamail.api.email.config.OpenPgpSigningConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.converter.EmailConverter;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.openpgpsupport.OpenPgpSupport;
import org.simplejavamail.internal.util.FinalizedMimeMessage;
import org.simplejavamail.mailer.internal.SessionBasedEmailToMimeMessageConverter;
import testutil.ConfigLoaderTestHelper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption.HEADERS_ONLY;
import static org.simplejavamail.internal.util.MiscUtil.readInputStreamToBytes;

class OpenPgpMimeTest {

    private static final Provider BC = new BouncyCastleProvider();
    private static final char[] PASSPHRASE = "test-passphrase".toCharArray();
    private static final char[] OPENPGP_JS_PASSPHRASE = "openpgpjs-fixture-passphrase".toCharArray();
    private static final int SIGNING_AND_ENCRYPTION_KEY_FLAGS = KeyFlags.CERTIFY_OTHER | KeyFlags.SIGN_DATA
            | KeyFlags.ENCRYPT_COMMS | KeyFlags.ENCRYPT_STORAGE;
    private static TestKey firstKey;
    private static TestKey secondKey;
    private static TestKey keyWithSigningSubkey;
    private static TestKey expiredKey;
    private static TestKey encryptionOnlyKey;

    @BeforeAll
    static void generateKeys() throws Exception {
        firstKey = generateKey("First Recipient <first@example.com>");
        secondKey = generateKey("Second Recipient <second@example.com>");
        keyWithSigningSubkey = generateKeyWithSigningSubkey("Signing Subkey <subkey@example.com>");
        expiredKey = generateKey("Expired Recipient <expired@example.com>", SIGNING_AND_ENCRYPTION_KEY_FLAGS,
                new Date(System.currentTimeMillis() - 60_000L), 1);
        encryptionOnlyKey = generateKey("Encryption Recipient <encryption@example.com>",
                KeyFlags.CERTIFY_OTHER | KeyFlags.ENCRYPT_COMMS | KeyFlags.ENCRYPT_STORAGE, new Date(), 0);
    }

    @Test
    void signsAndVerifiesExactPlainMimeEntity() throws Exception {
        final Email source = basicEmail("Signed body")
                .signWithOpenPgp(signing(firstKey))
                .buildEmail();

        final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(source);
        final byte[] firstWrite = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
        final byte[] secondWrite = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
        final Email parsed = EmailConverter.mimeMessageToEmail(protectedMessage, null, receiving(firstKey));

        assertThat(protectedMessage).isInstanceOf(FinalizedMimeMessage.class);
        assertThat(protectedMessage.isMimeType("multipart/signed")).isTrue();
        assertThat(new ContentType(protectedMessage.getContentType()).getParameter("protocol"))
                .isEqualToIgnoringCase("application/pgp-signature");
        assertThat(firstWrite).containsExactly(secondWrite);
        assertThat(parsed.getPlainText()).isEqualTo("Signed body");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
        assertThat(parsed.getInspection().getOpenPgp().getSignatures().get(0).getSignerKeyId()).isNotBlank();
        assertThat(parsed.getInspection().getOpenPgp().getSignatures().get(0).getSigningKeyFingerprint()).hasSize(40);
        assertThat(parsed.getInspection().getOpenPgp().getSignatures().get(0).getHashAlgorithm()).isEqualTo("SHA256");
        assertThat(parsed.getInspection().getOriginalMessage()).isNull();
        final Email rawImport = SimpleJavaMail.fromDefaults().converter().fromEml(firstWrite).withOpenPgpReceiveConfig(receiving(firstKey)).toEmail();
        assertThat(rawImport.getInspection().getOriginalMessage().readAllBytes()).containsExactly(firstWrite);
    }

    @Test
    void mailerTemplatesProtectTheActualMimeOutputWithTheResolvedKeys() throws Exception {
        final Email defaults = roundTrip(SimpleJavaMail.fromDefaults().emailBuilder().startingBlank()
                .signWithOpenPgp(signing(firstKey))
                .encryptWithOpenPgp(encryption(firstKey))
                .buildEmail());
        final Email overrides = roundTrip(SimpleJavaMail.fromDefaults().emailBuilder().startingBlank()
                .signWithOpenPgp(signing(secondKey))
                .encryptWithOpenPgp(encryption(secondKey))
                .buildEmail());
        final Email source = basicEmail("template-protected content").withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults(false).build()).buildEmail();

        try (Mailer defaultMailer = SimpleJavaMail.fromDefaults().mailerBuilder().withProperty("mail.host", "localhost").withEmailDefaults(defaults).buildMailer();
             Mailer overrideMailer = SimpleJavaMail.fromDefaults().mailerBuilder()
                     .withProperty("mail.host", "localhost").withEmailDefaults(defaults).withEmailOverrides(overrides).buildMailer()) {
            assertRehearsedProtection(defaultMailer.rehearse(source), firstKey);
            assertRehearsedProtection(overrideMailer.rehearse(source), secondKey);
        }
        assertThat(source.getOpenPgpSigningConfig()).isNull();
        assertThat(source.getOpenPgpEncryptionConfig()).isNull();
    }

    @Test
    void fluentConversionRetainsOpenPgpReceiveOptionsAndProtectedBytes() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.fromDefaults();
        final Email source = basicEmail("Fluent protected body")
                .signWithOpenPgp(signing(firstKey)).encryptWithOpenPgp(encryption(firstKey)).buildEmail();
        final MimeMessage protectedMessage = mail.converter().fromEmail(source).toMimeMessage();
        final byte[] originalBytes = mail.converter().fromMimeMessage(protectedMessage).toEmlBytes();
        final Email fromMime = mail.converter().fromMimeMessage(protectedMessage).withOpenPgpReceiveConfig(receiving(firstKey)).toEmail();
        final Email fromEml = mail.converter().fromEml(originalBytes).withOpenPgpReceiveConfig(receiving(firstKey)).toEmail();

        for (final Email result : new Email[] {fromMime, fromEml}) {
            assertThat(result.getPlainText()).isEqualTo("Fluent protected body");
            assertThat(result.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
            assertThat(result.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
        }
        assertThat(mail.converter().fromMimeMessage(protectedMessage).toEmlBytes()).containsExactly(originalBytes);
    }

    @Test
    void exactEmlBypassesOpenPgpTemplatesWithoutChangingItsBytes() throws Exception {
        final byte[] exactBytes = ("From: sender@example.com\r\nTo: receiver@example.com\r\n"
                + "Subject: Exact source\r\nMIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nOriginal content\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        final Email exact = SimpleJavaMail.fromDefaults().emailBuilder().startingFromExactEml(exactBytes)
                .withEnvelopeRecipients("receiver@example.com")
                .buildEmail();
        final Email defaults = SimpleJavaMail.fromDefaults().emailBuilder().startingBlank()
                .signWithOpenPgp(signing(firstKey))
                .encryptWithOpenPgp(encryption(firstKey))
                .buildEmail();

        try (Mailer mailer = SimpleJavaMail.fromDefaults().mailerBuilder().withEmailDefaults(defaults).buildMailer()) {
            final MailRehearsal rehearsal = mailer.rehearse(exact);
            assertThat(rehearsal.getEmlBytes()).containsExactly(exactBytes);
            assertThat(rehearsal.getEffectiveEmail().getOpenPgpSigningConfig()).isNull();
            assertThat(rehearsal.getEffectiveEmail().getOpenPgpEncryptionConfig()).isNull();
        }
    }

    private static void assertRehearsedProtection(final MailRehearsal rehearsal, final TestKey expectedKey) {
        final Email parsed = EmailConverter.emlToEmailWithOpenPgp(new ByteArrayInputStream(rehearsal.getEmlBytes()), receiving(expectedKey));
        assertThat(parsed.getPlainText()).isEqualTo("template-protected content");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
    }

	@Test
	void interpretsDeliveryReportsOnlyAfterOpeningProtectedMail() throws Exception {
		final String notification = "From: postmaster@example.test\r\nMIME-Version: 1.0\r\n"
				+ "Content-Type: multipart/report; report-type=delivery-status; boundary=dsn\r\n\r\n"
				+ "--dsn\r\nContent-Type: text/plain\r\n\r\nDelivery failed\r\n"
				+ "--dsn\r\nContent-Type: message/delivery-status\r\n\r\n"
				+ "Reporting-MTA: dns; relay.example.test\r\nOriginal-Envelope-Id: protected-attempt\r\n\r\n"
				+ "Final-Recipient: rfc822; reader@example.test\r\nAction: failed\r\nStatus: 5.1.1\r\n\r\n--dsn--\r\n";
		final Session session = Session.getInstance(new Properties());
		final MimeMessage clear = new MimeMessage(session, new ByteArrayInputStream(notification.getBytes(StandardCharsets.UTF_8)));
		final Email identity = basicEmail("unused").buildEmail();
		final MimeMessage encrypted = new OpenPgpSupport().encryptMessage(session, identity, clear, encryption(firstKey));
		final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(encrypted);
		final Email opaque = EmailConverter.mimeMessageToEmail(encrypted);
		assertThat(opaque.getDeliveryStatusReport()).isNull();
		final Email opened = EmailConverter.mimeMessageToEmail(encrypted, null, receiving(firstKey));
		assertThat(opened.getDeliveryStatusReport().getEnvelopeId()).isEqualTo("protected-attempt");
		assertThat(opened.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
		assertThat(opened.getInspection().getOriginalMessage()).isNull();
		final Email rawImport = SimpleJavaMail.fromDefaults().converter().fromEml(protectedBytes)
				.withOpenPgpReceiveConfig(receiving(firstKey)).toEmail();
		assertThat(rawImport.getInspection().getOriginalMessage().readAllBytes()).containsExactly(protectedBytes);
	}

	@Test
	void signsAndVerifiesComplexNestedMimeEntity() throws Exception {
		final byte[] attachmentBytes = new byte[]{0, 1, 2, 3, (byte) 0xff};
		final byte[] embeddedBytes = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
		final String calendar = "BEGIN:VCALENDAR\r\nMETHOD:REQUEST\r\nEND:VCALENDAR\r\n";
		final Email source = basicEmail("Héllo with trailing space ")
				.withContentEncodingConfig(ContentEncodingConfig.builder().withPlainTextContentTransferEncoding(ContentTransferEncoding.QUOTED_PRINTABLE).withHTMLTextContentTransferEncoding(ContentTransferEncoding.BASE_64).withCalendarTextContentTransferEncoding(ContentTransferEncoding.QUOTED_PRINTABLE).build())
				.withHTMLText("<p>Héllo <img src=\"cid:logo\"></p>")
				.withCalendarText(CalendarMethod.REQUEST, calendar)
				.withEmbeddedImage("logo", embeddedBytes, "image/png")
				.withAttachment(AttachmentResource.builder().withName("proof.bin").withData(attachmentBytes, "application/octet-stream").withContentTransferEncoding(ContentTransferEncoding.BASE_64).build())
				.signWithOpenPgp(signing(firstKey))
				.buildEmail();

		final Email parsed = EmailConverter.mimeMessageToEmail(
				EmailConverter.emailToMimeMessage(source), null, receiving(firstKey));

		assertThat(parsed.getPlainText()).isEqualTo("Héllo with trailing space ");
		assertThat(parsed.getHTMLText()).isEqualTo("<p>Héllo <img src=\"cid:logo\"></p>");
		assertThat(parsed.getCalendarMethod()).isEqualTo(CalendarMethod.REQUEST);
		assertThat(parsed.getCalendarText()).isEqualTo(calendar);
		assertThat(parsed.getAttachments()).extracting(AttachmentResource::getName).containsExactly("proof.bin");
		assertThat(parsed.getAttachments().get(0).readAllBytes())
				.containsExactly(attachmentBytes);
		assertThat(parsed.getEmbeddedImages()).extracting(AttachmentResource::getName).containsExactly("logo");
		assertThat(parsed.getEmbeddedImages().get(0).readAllBytes())
				.containsExactly(embeddedBytes);
		assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
	}

    @Test
    void tamperingIsInvalidButClearContentRemainsReadable() throws Exception {
        final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("original body")
						.withContentEncodingConfig(ContentEncodingConfig.builder().withPlainTextContentTransferEncoding(org.simplejavamail.api.email.ContentTransferEncoding.BIT7).build())
						.signWithOpenPgp(signing(firstKey))
						.buildEmail());
        final byte[] original = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
        final byte[] tampered = replaceAscii(original, "original body", "tampered body");

        final Email parsed = EmailConverter.emlToEmailWithOpenPgp(
                new ByteArrayInputStream(tampered), receiving(firstKey));

        assertThat(parsed.getPlainText()).isEqualTo("tampered body");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.INVALID);
    }

    @Test
    void missingVerificationKeyIsDistinctFromInvalidSignature() throws Exception {
        final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
                basicEmail("readable").signWithOpenPgp(signing(firstKey)).buildEmail());

        final Email parsed = EmailConverter.mimeMessageToEmail(protectedMessage, null, OpenPgpReceiveConfig.builder().build());

        assertThat(parsed.getPlainText()).isEqualTo("readable");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.UNVERIFIED);
    }

    @Test
    void encryptsForMultipleRecipientsAndSecondRecipientDecrypts() throws Exception {
        final OpenPgpEncryptionConfig encryption = OpenPgpEncryptionConfig.builder()
                .addRecipientPublicKeyRing(firstKey.publicRing)
                .addRecipientPublicKeyRing(secondKey.publicRing)
                .build();
        final Email source = basicEmail("Héllo encrypted")
                .withAttachment("notes.txt", new ByteArrayDataSource("attachment".getBytes(StandardCharsets.UTF_8), "text/plain"))
                .encryptWithOpenPgp(encryption)
                .buildEmail();

        final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(source);
        final Email parsed = EmailConverter.mimeMessageToEmail(protectedMessage, null, receiving(secondKey));

        assertThat(protectedMessage.isMimeType("multipart/encrypted")).isTrue();
        assertThat(parsed.getPlainText()).isEqualTo("Héllo encrypted");
        assertThat(parsed.getAttachments()).extracting(AttachmentResource::getName).contains("notes.txt");
        assertThat(readInputStreamToBytes(parsed.getAttachments().get(0).getDataSource().getInputStream()))
                .containsExactly("attachment".getBytes(StandardCharsets.UTF_8));
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getRecipientKeyIds()).hasSize(2);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getEncryptionAlgorithm()).isEqualTo("AES256");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.UNSIGNED);
    }

    @Test
    void signThenEncryptRoundTripsNestedMultipart() throws Exception {
        final Email source = basicEmail("signed and encrypted")
                .withHTMLText("<strong>signed and encrypted</strong>")
                .signWithOpenPgp(signing(firstKey))
                .encryptWithOpenPgp(encryption(firstKey))
                .buildEmail();

        final Email parsed = EmailConverter.mimeMessageToEmail(
                EmailConverter.emailToMimeMessage(source), null, receiving(firstKey));

        assertThat(parsed.getPlainText()).isEqualTo("signed and encrypted");
        assertThat(parsed.getHTMLText()).isEqualTo("<strong>signed and encrypted</strong>");
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
    }

	@Test
	void configuredAlgorithmsAreApplied() throws Exception {
		final OpenPgpSigningConfig signingConfig = OpenPgpSigningConfig.builder()
				.secretKeyRing(firstKey.secretRing)
				.passphrase(PASSPHRASE)
				.hashAlgorithm(OpenPgpSigningConfig.HashAlgorithm.SHA512)
				.build();
		final OpenPgpEncryptionConfig encryptionConfig = OpenPgpEncryptionConfig.builder()
				.addRecipientPublicKeyRing(firstKey.publicRing)
				.symmetricAlgorithm(OpenPgpEncryptionConfig.SymmetricAlgorithm.AES_128)
				.build();

		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(roundTrip(basicEmail("configured algorithms")
				.signWithOpenPgp(signingConfig)
				.encryptWithOpenPgp(encryptionConfig)
				.buildEmail()));
		final Email parsed = EmailConverter.mimeMessageToEmail(protectedMessage, null, receiving(firstKey));

		assertThat(parsed.getInspection().getOpenPgp().getSignatures().get(0).getHashAlgorithm()).isEqualTo("SHA512");
		assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getEncryptionAlgorithm()).isEqualTo("AES128");
	}

    @Test
    void repeatedProtectionLayersUseTheSharedConfiguredTraversalInsteadOfAPrivateTwoLayerCeiling() throws Exception {
        final Email source = basicEmail("bounded nesting").signWithOpenPgp(signing(firstKey)).buildEmail();
        final MimeMessage signed = EmailConverter.emailToMimeMessage(source);
        final OpenPgpSupport support = new OpenPgpSupport();
        final MimeMessage once = support.encryptMessage(signed.getSession(), source, signed, encryption(firstKey));
        final byte[] bytes = EmailConverter.mimeMessageToEMLByteArray(support.encryptMessage(signed.getSession(), source, once, encryption(firstKey)));
        final Email complete = SimpleJavaMail.fromDefaults().converter().fromEml(bytes).withOpenPgpReceiveConfig(receiving(firstKey)).toEmail();
        assertThat(complete.getPlainText()).isEqualTo("bounded nesting");
        assertThat(complete.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
        assertThat(complete.getInspection().getOpenPgp().getDecryptions()).hasSize(2)
                .allSatisfy(attempt -> assertThat(attempt.getStatus()).isEqualTo(DecryptionStatus.DECRYPTED));
        final Email bounded = SimpleJavaMail.fromDefaults().converter().fromEml(bytes).withOpenPgpReceiveConfig(receiving(firstKey))
                .withImportLimitsConfig(ImportLimitsConfig.builder().withMaximumNestingDepth(2).build()).toEmail();
        assertThat(bounded.getProblems()).anyMatch(problem -> problem.getCode() == EmailProblem.Code.IMPORT_LIMIT_EXCEEDED);
        assertThat(bounded.getInspection().getPlainText().getSignatureStatus()).isNotEqualTo(SignatureStatus.VERIFIED);
        assertThat(bounded.getInspection().getOriginalMessage().readAllBytes()).containsExactly(bytes);
    }

    @Test
    void missingDecryptionKeyPreservesOriginalProtectedBytes() throws Exception {
        final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
                basicEmail("secret").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
        final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);

        final Email parsed = SimpleJavaMail.fromDefaults().converter().fromEml(protectedBytes)
                .withOpenPgpReceiveConfig(OpenPgpReceiveConfig.builder().build()).toEmail();

        assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.UNAVAILABLE);
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus().name()).isEqualTo("UNKNOWN");
        assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(protectedBytes);
    }

    @Test
    void aConfiguredNestingStopDoesNotInventAFailedDecryptionOrAbsentInnerSignature() throws Exception {
        final Email source = basicEmail("bounded encrypted layers").encryptWithOpenPgp(encryption(firstKey)).buildEmail();
        final MimeMessage encrypted = EmailConverter.emailToMimeMessage(source);
        final OpenPgpSupport support = new OpenPgpSupport();
        final MimeMessage twice = support.encryptMessage(encrypted.getSession(), source, encrypted, encryption(firstKey));
        final byte[] original = EmailConverter.mimeMessageToEMLByteArray(support.encryptMessage(encrypted.getSession(), source, twice, encryption(firstKey)));
        final Email parsed = SimpleJavaMail.fromDefaults().converter().fromEml(original).withOpenPgpReceiveConfig(receiving(firstKey))
                .withImportLimitsConfig(ImportLimitsConfig.builder().withMaximumNestingDepth(2).build()).toEmail();
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.UNKNOWN);
        assertThat(parsed.getProblems()).anyMatch(problem -> problem.getCode() == EmailProblem.Code.IMPORT_LIMIT_EXCEEDED);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions()).extracting(attempt -> attempt.getStatus())
                .containsExactly(DecryptionStatus.DECRYPTED, DecryptionStatus.DECRYPTED, DecryptionStatus.DEFERRED);
        assertThat(parsed.getProblems()).noneMatch(problem -> problem.getCode() == EmailProblem.Code.PROTECTION_FAILED);
        assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(original);
    }

    @Test
    void unreadableInnerEncryptionRemainsUnknownAfterOpeningTheOuterLayer() throws Exception {
        final Email source = basicEmail("inner encrypted content").encryptWithOpenPgp(encryption(firstKey)).buildEmail();
        final MimeMessage inner = EmailConverter.emailToMimeMessage(source);
        final MimeMessage outer = new OpenPgpSupport().encryptMessage(inner.getSession(), source, inner, encryption(secondKey));
        final byte[] original = EmailConverter.mimeMessageToEMLByteArray(outer);
        final OpenPgpReceiveConfig missingInnerKey = OpenPgpReceiveConfig.builder()
                .addDecryptionKeyRing(secondKey.secretRing, PASSPHRASE).build();
        final OpenPgpReceiveConfig wrongInnerPassphrase = OpenPgpReceiveConfig.builder()
                .addDecryptionKeyRing(secondKey.secretRing, PASSPHRASE)
                .addDecryptionKeyRing(firstKey.secretRing, "wrong-passphrase").build();

        final Email parsed = SimpleJavaMail.fromDefaults().converter().fromEml(original).withOpenPgpReceiveConfig(missingInnerKey).toEmail();
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.UNKNOWN);
        assertThat(parsed.getInspection().getOpenPgp().getDecryptions()).extracting(attempt -> attempt.getStatus())
                .containsExactly(DecryptionStatus.DECRYPTED, DecryptionStatus.UNAVAILABLE);
        assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(original);
        assertThatThrownBy(() -> SimpleJavaMail.fromDefaults().converter().fromEml(original)
                .withOpenPgpReceiveConfig(wrongInnerPassphrase).toEmail()).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("could not be unlocked");
    }

    @Test
    void malformedEncryptedInputDoesNotClaimAnAbsentSignature() throws Exception {
        for (boolean includeCiphertextPart : new boolean[]{false, true}) {
            final byte[] original = ("From: sender@example.org\r\nMIME-Version: 1.0\r\n"
                    + "Content-Type: multipart/encrypted; boundary=broken; protocol=\"application/pgp-encrypted\"\r\n\r\n"
                    + "--broken\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                    + (includeCiphertextPart ? "--broken\r\nContent-Type: application/octet-stream\r\n\r\nnot OpenPGP ciphertext\r\n" : "")
                    + "--broken--\r\n").getBytes(StandardCharsets.UTF_8);
            final Email parsed = EmailConverter.emlToEmailWithOpenPgp(new ByteArrayInputStream(original), receiving(firstKey));
            assertThat(parsed.getInspection().getPlainText().getSignatureStatus().name()).isEqualTo("UNKNOWN");
            assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.FAILED);
            assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(original);
        }
    }

    @Test
    void inspectionFailureBeforeClassificationDoesNotInventPlainContent() throws Exception {
        final MimeMessage unreadable = org.mockito.Mockito.mock(MimeMessage.class);
        org.mockito.Mockito.when(unreadable.isMimeType(org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new jakarta.mail.MessagingException("MIME classification unavailable"));

        final var result = new OpenPgpSupport().openIncomingLayer(Session.getInstance(new Properties()), unreadable, null);
        assertThat(result.isRecognized()).isFalse();
        assertThat(result.getEffectiveMimeMessage()).isSameAs(unreadable);
        assertThat(result.isInspectionComplete()).isFalse();
        assertThat(result.getSignatures()).isEmpty();
        assertThat(result.getDecryptions()).isEmpty();
    }

	@Test
	void tamperedCiphertextIsRejectedAndProtectedBytesRemainAvailable() throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("untampered secret").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final byte[] tamperedBytes = tamperArmoredPayload(
				EmailConverter.mimeMessageToEMLByteArray(protectedMessage));

		final Email parsed = EmailConverter.emlToEmailWithOpenPgp(
				new ByteArrayInputStream(tamperedBytes), receiving(firstKey));

		assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.FAILED);
		assertThat(parsed.getInspection().getPlainText().getSignatureStatus().name()).isEqualTo("UNKNOWN");
		assertThat(parsed.getPlainText()).isNotEqualTo("untampered secret");
		assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(tamperedBytes);
    }

	@Test
	void matchingSecretKeyWithWrongPassphraseIsAnOperationConfigurationFailure() throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("secret").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
		final OpenPgpReceiveConfig wrongPassphrase = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, "wrong-passphrase")
				.build();

        assertThatThrownBy(() -> EmailConverter.mimeMessageToEmail(protectedMessage, null, wrongPassphrase))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("could not be unlocked");
    }

	@Test
	void passphraseProviderOverridesTheKeyRingFallbackWithoutConsumingItsArray() throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("provider secret").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final AtomicLong requestedKeyId = new AtomicLong();
		final char[] providedPassphrase = PASSPHRASE.clone();
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, "wrong-passphrase")
				.passphraseProvider(keyId -> {
					requestedKeyId.set(keyId);
					return providedPassphrase;
				})
				.build();

		final Email parsed = EmailConverter.mimeMessageToEmail(protectedMessage, null, receiveConfig);

		assertThat(parsed.getPlainText()).isEqualTo("provider secret");
		assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
		assertThat(requestedKeyId).hasValue(firstKey.keyId);
		assertThat(providedPassphrase).containsExactly(PASSPHRASE);
	}

	@ParameterizedTest
	@ValueSource(strings = {"static-mime", "static-eml", "fluent-mime", "fluent-eml"})
	void passphraseProviderFailureEscapesPublicImportTargets(final String target) throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("provider exception").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final IllegalStateException vaultFailure = new IllegalStateException("vault unavailable");
		final AtomicLong requestedKeyId = new AtomicLong();
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> {
					requestedKeyId.set(keyId);
					throw vaultFailure;
				})
				.build();

		assertThatThrownBy(() -> {
			switch (target) {
				case "static-mime":
					EmailConverter.mimeMessageToEmail(protectedMessage, null, receiveConfig);
					break;
				case "static-eml": {
					final byte[] encryptedEml = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
					EmailConverter.emlToEmailWithOpenPgp(new ByteArrayInputStream(encryptedEml), receiveConfig);
					break;
				}
				case "fluent-mime":
					SimpleJavaMail.fromDefaults().converter().fromMimeMessage(protectedMessage)
							.withOpenPgpReceiveConfig(receiveConfig).toEmail();
					break;
				case "fluent-eml": {
					final byte[] encryptedEml = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);
					SimpleJavaMail.fromDefaults().converter().fromEml(encryptedEml)
							.withOpenPgpReceiveConfig(receiveConfig).toEmail();
					break;
				}
				default:
					throw new AssertionError("Unknown import target: " + target);
			}
		}).isSameAs(vaultFailure);
		assertThat(requestedKeyId).hasValue(firstKey.keyId);
	}

	@ParameterizedTest
	@ValueSource(strings = {"mime", "eml"})
	void receiveOptionsRejectDirectArtifactTargetsBeforeCallingProvider(final String source) throws Exception {
		final MimeMessage encrypted = EmailConverter.emailToMimeMessage(
				basicEmail("unchanged original artifact").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final AtomicLong requests = new AtomicLong();
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> {
					requests.incrementAndGet();
					throw new IllegalStateException("unused provider");
				}).build();

		assertThatThrownBy(() -> {
			if ("mime".equals(source)) {
				SimpleJavaMail.fromDefaults().converter().fromMimeMessage(encrypted)
						.withOpenPgpReceiveConfig(receiveConfig).toEmlResult();
			} else {
				final byte[] encryptedEml = EmailConverter.mimeMessageToEMLByteArray(encrypted);
				SimpleJavaMail.fromDefaults().converter().fromEml(encryptedEml)
						.withOpenPgpReceiveConfig(receiveConfig).toMimeMessageResult();
			}
		}).isInstanceOf(IllegalStateException.class).hasMessageContaining("Receive-side options apply to");
		assertThat(requests).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(strings = {"signed", "encrypted"})
	void passphraseProviderFailureEscapesOuterProtectionRecovery(final String outerProtection) throws Exception {
		final Email source = basicEmail("nested provider exception").encryptWithOpenPgp(encryption(firstKey)).buildEmail();
		final MimeMessage encrypted = EmailConverter.emailToMimeMessage(source);
		final OpenPgpSupport openPgp = new OpenPgpSupport();
		final MimeMessage outer = "signed".equals(outerProtection)
				? openPgp.signMessage(encrypted.getSession(), source, encrypted, signing(secondKey))
				: openPgp.encryptMessage(encrypted.getSession(), source, encrypted, encryption(secondKey));
		final IllegalStateException vaultFailure = new IllegalStateException("inner vault unavailable");
		final AtomicLong failedKeyId = new AtomicLong();
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addVerificationKeyRing(secondKey.publicRing)
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.addDecryptionKeyRing(secondKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> {
					if (keyId == firstKey.keyId) {
						failedKeyId.set(keyId);
						throw vaultFailure;
					}
					return PASSPHRASE.clone();
				})
				.build();

		assertThatThrownBy(() -> EmailConverter.mimeMessageToEmail(outer, null, receiveConfig)).isSameAs(vaultFailure);
		assertThat(failedKeyId).hasValue(firstKey.keyId);
	}

	@Test
	void passphraseProviderNullUsesFallbackAndRemainsLazyUntilDecryption() throws Exception {
		final AtomicLong requests = new AtomicLong();
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> {
					requests.incrementAndGet();
					return null;
				})
				.build();
		assertThat(receiveConfig.getPassphraseProvider()).isNotNull();
		assertThat(receiveConfig.getDecryptionKeyRings()).hasSize(1);
		assertThat(requests).hasValue(0);
		final MimeMessage encrypted = EmailConverter.emailToMimeMessage(
				basicEmail("fallback secret").encryptWithOpenPgp(encryption(firstKey)).buildEmail());

		final Email parsed = EmailConverter.mimeMessageToEmail(encrypted, null, receiveConfig);

		assertThat(parsed.getPlainText()).isEqualTo("fallback secret");
		assertThat(parsed.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
		assertThat(requests.get()).isGreaterThan(0);
	}

	@Test
	void passphraseProviderCancellationAndErrorsRetainTheirIdentity() throws Exception {
		final MimeMessage encrypted = EmailConverter.emailToMimeMessage(
				basicEmail("stopped provider").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final CancellationException cancellation = new CancellationException("lookup cancelled");
		final OpenPgpReceiveConfig cancelled = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> { throw cancellation; }).build();
		final AssertionError error = new AssertionError("lookup error");
		final OpenPgpReceiveConfig failed = OpenPgpReceiveConfig.builder()
				.addDecryptionKeyRing(firstKey.secretRing, PASSPHRASE)
				.passphraseProvider(keyId -> { throw error; }).build();

		assertThatThrownBy(() -> EmailConverter.mimeMessageToEmail(encrypted, null, cancelled)).isSameAs(cancellation);
		assertThatThrownBy(() -> EmailConverter.mimeMessageToEmail(encrypted, null, failed)).isSameAs(error);
	}

	@Test
	void configuredSigningSubkeyCanBeSelectedFromOneSecretKeyRing() throws Exception {
		final OpenPgpSigningConfig signingConfig = OpenPgpSigningConfig.builder()
				.secretKeyRing(keyWithSigningSubkey.secretRing)
				.passphrase(PASSPHRASE)
				.signingKeyId(keyWithSigningSubkey.keyId)
				.build();

		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				roundTrip(basicEmail("selected signer").signWithOpenPgp(signingConfig).buildEmail()));
		final Email parsed = EmailConverter.mimeMessageToEmail(
				protectedMessage, null, receiving(keyWithSigningSubkey));

		assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
		assertThat(parsed.getInspection().getOpenPgp().getSignatures().get(0).getSignerKeyId())
				.isEqualTo(String.format(Locale.ROOT, "%016X", keyWithSigningSubkey.keyId));
	}

	@Test
	void expiredKeysAreRejectedWhenApplyingNewProtection() {
		assertThatThrownBy(() -> EmailConverter.emailToMimeMessage(
				basicEmail("expired signer").signWithOpenPgp(signing(expiredKey)).buildEmail()))
				.isInstanceOf(org.simplejavamail.MailException.class)
				.hasMessage("Unable to sign OpenPGP/MIME message");

		final OpenPgpSigningConfig explicitlySelectedExpiredKey = OpenPgpSigningConfig.builder()
				.secretKeyRing(expiredKey.secretRing)
				.passphrase(PASSPHRASE)
				.signingKeyId(expiredKey.keyId)
				.build();
		assertThatThrownBy(() -> EmailConverter.emailToMimeMessage(
				basicEmail("explicit expired signer")
						.signWithOpenPgp(explicitlySelectedExpiredKey)
						.buildEmail()))
				.isInstanceOf(org.simplejavamail.MailException.class)
				.hasMessage("Unable to sign OpenPGP/MIME message");

		assertThatThrownBy(() -> EmailConverter.emailToMimeMessage(
				basicEmail("expired recipient").encryptWithOpenPgp(encryption(expiredKey)).buildEmail()))
				.isInstanceOf(org.simplejavamail.MailException.class)
				.hasMessage("Unable to encrypt OpenPGP/MIME message");
	}

	@Test
	void configuredEncryptionOnlyKeyCannotCreateSignatures() {
		final OpenPgpSigningConfig signingConfig = OpenPgpSigningConfig.builder()
				.secretKeyRing(encryptionOnlyKey.secretRing)
				.passphrase(PASSPHRASE)
				.signingKeyId(encryptionOnlyKey.keyId)
				.build();

		assertThatThrownBy(() -> EmailConverter.emailToMimeMessage(
				basicEmail("not signable").signWithOpenPgp(signingConfig).buildEmail()))
				.isInstanceOf(org.simplejavamail.MailException.class)
				.hasMessage("Unable to sign OpenPGP/MIME message");
	}

	@Test
	void signsEncryptsAndReadsMessagesConcurrently() throws Exception {
		final OpenPgpSigningConfig signingConfig = signing(firstKey);
		final OpenPgpEncryptionConfig encryptionConfig = encryption(secondKey);
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addVerificationKeyRing(firstKey.publicRing)
				.addDecryptionKeyRing(secondKey.secretRing, PASSPHRASE)
				.build();
		final ExecutorService executor = Executors.newFixedThreadPool(4);
		final List<Future<Email>> receivedMessages = new ArrayList<>();
		try {
			for (int messageIndex = 0; messageIndex < 8; messageIndex++) {
				final String body = "concurrent message " + messageIndex;
				receivedMessages.add(executor.submit(() -> {
					final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(basicEmail(body)
							.signWithOpenPgp(signingConfig)
							.encryptWithOpenPgp(encryptionConfig)
							.buildEmail());
					return EmailConverter.mimeMessageToEmail(protectedMessage, null, receiveConfig);
				}));
			}

			for (int messageIndex = 0; messageIndex < receivedMessages.size(); messageIndex++) {
				final Email received = receivedMessages.get(messageIndex).get(30, TimeUnit.SECONDS);
				assertThat(received.getPlainText()).isEqualTo("concurrent message " + messageIndex);
				assertThat(received.getInspection().getPlainText().getSignatureStatus())
						.isEqualTo(SignatureStatus.VERIFIED);
				assertThat(received.getInspection().getOpenPgp().getDecryptions().get(0).getStatus())
						.isEqualTo(DecryptionStatus.DECRYPTED);
			}
		} finally {
			executor.shutdownNow();
		}
	}

	@Test
	void signedMessageRemainsReadableWhenOpenPgpModuleIsAbsent() throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("readable without module").signWithOpenPgp(signing(firstKey)).buildEmail());
		final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);

		try (MockedStatic<ModuleLoader> moduleLoader = org.mockito.Mockito.mockStatic(
				ModuleLoader.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
			moduleLoader.when(ModuleLoader::openPgpModuleAvailable).thenReturn(false);

			final Email parsed = SimpleJavaMail.fromDefaults().converter().fromEml(protectedBytes).toEmail();

			assertThat(parsed.getPlainText()).isEqualTo("readable without module");
			assertThat(parsed.getInspection().getPlainText().getSignatureStatus().name()).isEqualTo("UNKNOWN");
			assertThat(parsed.getInspection().getOpenPgp().getDecryptions()).isEmpty();
			assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(protectedBytes);
		}
	}

	@Test
	void encryptedMessageRemainsIntactWhenOpenPgpModuleIsAbsent() throws Exception {
		final MimeMessage protectedMessage = EmailConverter.emailToMimeMessage(
				basicEmail("encrypted without module").encryptWithOpenPgp(encryption(firstKey)).buildEmail());
		final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(protectedMessage);

		try (MockedStatic<ModuleLoader> moduleLoader = org.mockito.Mockito.mockStatic(
				ModuleLoader.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
			moduleLoader.when(ModuleLoader::openPgpModuleAvailable).thenReturn(false);

			final Email parsed = SimpleJavaMail.fromDefaults().converter().fromEml(protectedBytes).toEmail();
			assertThat(parsed.getInspection().getPlainText().getSignatureStatus().name()).isEqualTo("UNKNOWN");
			assertThat(parsed.getInspection().getOpenPgp().getDecryptions()).singleElement()
                    .satisfies(attempt -> assertThat(attempt.getStatus()).isEqualTo(DecryptionStatus.UNAVAILABLE));
			assertThat(parsed.getInspection().getOriginalMessage().readAllBytes()).containsExactly(protectedBytes);
			assertThat(parsed.getPlainText()).isNull();
		}
	}

    @Test
    void dkimOpenPgpAndDeliveryMetadataComposeWithoutSubtypeMatrix() throws Exception {
        final KeyPairGenerator dkimKeyGenerator = KeyPairGenerator.getInstance("RSA");
        dkimKeyGenerator.initialize(1024);
        final KeyPair dkimPair = dkimKeyGenerator.generateKeyPair();
        final byte[] dkimKey = dkimPair.getPrivate().getEncoded();
        final Email email = basicEmail("composed")
                .from("sender@supersecret-testing-domain.com")
                .withBounceTo("bounce@example.com")
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotification(HEADERS_ONLY, FAILURE).build())
                .signWithOpenPgp(signing(firstKey))
                .signWithDomainKey(DkimConfig.builder()
                        .dkimPrivateKeyData(dkimKey)
                        .dkimSigningDomain("supersecret-testing-domain.com")
                        .dkimSelector("selector")
                        .build())
                .buildEmailCompletedWithDefaultsAndOverrides();
        final Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder().withSMTPServer("localhost", 25).withProperty("mail.host", "localhost").buildMailer();

        final PreparedMail prepared = SessionBasedEmailToMimeMessageConverter.convertAndLogPreparedMail(
                mailer.getSession(), email);
        final Email parsed = EmailConverter.mimeMessageToEmail(prepared.getMimeMessage(), null, receiving(firstKey));

        assertThat(prepared.getMimeMessage().getHeader("DKIM-Signature", null)).isNotBlank();
        assertThat(prepared.getDeliveryEnvelope().getEnvelopeFrom()).isEqualTo("bounce@example.com");
        assertThat(prepared.getDeliveryEnvelope().getDeliveryStatusNotification().getReturnOption())
                .isEqualTo(HEADERS_ONLY);
        assertThat(parsed.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
        testutil.DkimSubmissionAssertions.assertPreserved(prepared, mailer.getSession(), dkimPair.getPublic());
        mailer.close();
    }

    @Test
    void rejectsMixingSmimeAndOpenPgp() {
        assertThatThrownBy(() -> basicEmail("body")
                .signWithSmime(org.mockito.Mockito.mock(SmimeSigningConfig.class))
                .signWithOpenPgp(OpenPgpSigningConfig.builder()
                        .secretKeyRing(new byte[]{1}).passphrase(new char[0]).build())
                .buildEmail())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("S/MIME and OpenPGP/MIME are both configured")
                .hasMessageContaining("not wrapping one inside the other")
                .hasMessageContaining("Choose the format your recipients support")
                .hasMessageContaining("clearSmime() or clearOpenPgp() before buildEmail()")
                .hasMessageContaining("If defaults or overrides supply it, adjust those templates or suppress that setting on the email being sent");
    }

    @Test
    void clearingSmimeResolvesConflictAndKeepsOpenPgp() {
        final OpenPgpSigningConfig openPgpConfig = OpenPgpSigningConfig.builder()
                .secretKeyRing(new byte[]{1}).passphrase(new char[0]).build();

        final Email email = basicEmail("body")
                .signWithSmime(org.mockito.Mockito.mock(SmimeSigningConfig.class))
                .signWithOpenPgp(openPgpConfig)
                .clearSmime()
                .buildEmail();

        assertThat(email.getSmimeSigningConfig()).isNull();
        assertThat(email.getSmimeEncryptionConfig()).isNull();
        assertThat(email.getOpenPgpSigningConfig()).isSameAs(openPgpConfig);
    }

    @Test
    void clearingOpenPgpResolvesConflictAndKeepsSmime() {
        final SmimeSigningConfig smimeConfig = org.mockito.Mockito.mock(SmimeSigningConfig.class);

        final Email email = basicEmail("body")
                .signWithSmime(smimeConfig)
                .signWithOpenPgp(OpenPgpSigningConfig.builder()
                        .secretKeyRing(new byte[]{1}).passphrase(new char[0]).build())
                .clearOpenPgp()
                .buildEmail();

        assertThat(email.getOpenPgpSigningConfig()).isNull();
        assertThat(email.getOpenPgpEncryptionConfig()).isNull();
        assertThat(email.getSmimeSigningConfig()).isSameAs(smimeConfig);
    }

    @Test
    void secretConfigurationStaysRedactedAndCanSignAfterEmailSerialization() throws Exception {
        final Email email = basicEmail("body").signWithOpenPgp(signing(firstKey)).buildEmail();

        assertThat(email.toString()).doesNotContain("test-passphrase");
        assertThat(email.getOpenPgpSigningConfig().toString()).doesNotContain("test-passphrase");

        final Email restored = roundTrip(email);
        assertThat(restored.getOpenPgpSigningConfig()).isEqualTo(email.getOpenPgpSigningConfig());
        assertThat(restored.toString()).doesNotContain("test-passphrase");
        final Email verified = EmailConverter.mimeMessageToEmail(EmailConverter.emailToMimeMessage(restored), null, receiving(firstKey));
        assertThat(verified.getPlainText()).isEqualTo("body");
        assertThat(verified.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
    }

    @Test
    void encryptionOnlySnapshotRetainsPublicKeysAndCipherWithoutSigningMaterial() throws Exception {
        final Email restored = roundTrip(basicEmail("encrypted snapshot")
                .encryptWithOpenPgp(OpenPgpEncryptionConfig.builder().addRecipientPublicKeyRing(firstKey.publicRing)
                        .addRecipientPublicKeyRing(secondKey.publicRing)
                        .symmetricAlgorithm(OpenPgpEncryptionConfig.SymmetricAlgorithm.AES_192).build()).buildEmail());

        assertThat(restored.getOpenPgpSigningConfig()).isNull();
        final Email decrypted = EmailConverter.mimeMessageToEmail(EmailConverter.emailToMimeMessage(restored), null, receiving(secondKey));
        assertThat(decrypted.getPlainText()).isEqualTo("encrypted snapshot");
        assertThat(decrypted.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
        assertThat(decrypted.getInspection().getOpenPgp().getDecryptions().get(0).getRecipientKeyIds()).hasSize(2);
        assertThat(decrypted.getInspection().getOpenPgp().getDecryptions().get(0).getEncryptionAlgorithm()).isEqualTo("AES192");
    }

    @Test
    void protectedExactSnapshotKeepsAuthoritativeBytesAndDoesNotProtectAgain() throws Exception {
        final byte[] protectedBytes = EmailConverter.mimeMessageToEMLByteArray(EmailConverter.emailToMimeMessage(
                basicEmail("already protected snapshot").signWithOpenPgp(signing(firstKey))
                        .encryptWithOpenPgp(encryption(firstKey)).buildEmail()));
        final Email exact = roundTrip(SimpleJavaMail.fromDefaults().emailBuilder().startingFromExactEml(protectedBytes)
                .withEnvelopeRecipients("receiver@example.com").buildEmail());
        final Email invalidProtection = roundTrip(SimpleJavaMail.fromDefaults().emailBuilder().startingBlank()
                .signWithOpenPgp(OpenPgpSigningConfig.builder().secretKeyRing(new byte[]{1}).build())
                .encryptWithOpenPgp(OpenPgpEncryptionConfig.builder().addRecipientPublicKeyRing(new byte[]{2}).build()).buildEmail());

        try (Mailer mailer = SimpleJavaMail.fromDefaults().mailerBuilder().withEmailDefaults(invalidProtection).buildMailer()) {
            final MailRehearsal rehearsal = mailer.rehearse(exact);
            assertThat(rehearsal.getEmlBytes()).containsExactly(protectedBytes);
            assertThat(rehearsal.getEffectiveEmail().getOpenPgpSigningConfig()).isNull();
            assertThat(rehearsal.getEffectiveEmail().getOpenPgpEncryptionConfig()).isNull();
            final Email opened = EmailConverter.emlToEmailWithOpenPgp(new ByteArrayInputStream(rehearsal.getEmlBytes()), receiving(firstKey));
            assertThat(opened.getPlainText()).isEqualTo("already protected snapshot");
            assertThat(opened.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
            assertThat(opened.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);
        }
    }

    private static Email roundTrip(final Email email) throws Exception {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ObjectOutputStream objectOutput = new ObjectOutputStream(output)) {
            objectOutput.writeObject(email);
        }
        try (ObjectInputStream objectInput = new ObjectInputStream(new ByteArrayInputStream(output.toByteArray()))) {
            return (Email) objectInput.readObject();
        }
    }

	@Test
	void openPgpJsFixturesWorkInBothDirections() throws Exception {
		final byte[] publicKey = resource("openpgpjs/public-key.asc");
		final byte[] privateKey = resource("openpgpjs/private-key.asc");
		final OpenPgpReceiveConfig receiveConfig = OpenPgpReceiveConfig.builder()
				.addVerificationKeyRing(publicKey)
				.addDecryptionKeyRing(privateKey, OPENPGP_JS_PASSPHRASE)
				.build();

		final Email signedFixture = EmailConverter.emlToEmailWithOpenPgp(
				new ByteArrayInputStream(resource("openpgpjs/signed-mixed.eml")), receiveConfig);
		final Email encryptedFixture = EmailConverter.emlToEmailWithOpenPgp(
				new ByteArrayInputStream(resource("openpgpjs/encrypted-mixed.eml")), receiveConfig);

		assertThat(signedFixture.getPlainText()).isEqualTo("Héllo from OpenPGP.js");
		assertThat(signedFixture.getAttachments()).extracting(AttachmentResource::getName).containsExactly("proof.txt");
		assertThat(signedFixture.getAttachments().get(0).readAllData()).isEqualTo("independent fixture");
		assertThat(signedFixture.getInspection().getPlainText().getSignatureStatus()).isEqualTo(SignatureStatus.VERIFIED);
		assertThat(signedFixture.getInspection().getOpenPgp().getSignatures().get(0).getHashAlgorithm()).isEqualTo("SHA256");
		assertThat(encryptedFixture.getPlainText()).isEqualTo("Héllo from OpenPGP.js");
		assertThat(encryptedFixture.getInspection().getOpenPgp().getDecryptions().get(0).getStatus()).isEqualTo(DecryptionStatus.DECRYPTED);

		final OpenPgpSigningConfig signingConfig = OpenPgpSigningConfig.builder()
				.secretKeyRing(privateKey)
				.passphrase(OPENPGP_JS_PASSPHRASE)
				.build();
		final OpenPgpEncryptionConfig encryptionConfig = OpenPgpEncryptionConfig.builder()
				.addRecipientPublicKeyRing(publicKey)
				.build();
		final Path outputDirectory = Paths.get("target", "openpgpjs-interop");
		Files.createDirectories(outputDirectory);
		Files.write(outputDirectory.resolve("sjm-signed.eml"), EmailConverter.mimeMessageToEMLByteArray(
				EmailConverter.emailToMimeMessage(basicEmail("Simple Java Mail outbound interoperability")
						.withHTMLText("<p>independent verification</p>")
						.withAttachment("outbound.txt", "fixture".getBytes(StandardCharsets.UTF_8), "text/plain")
						.signWithOpenPgp(signingConfig)
						.buildEmail())));
		Files.write(outputDirectory.resolve("sjm-encrypted.eml"), EmailConverter.mimeMessageToEMLByteArray(
				EmailConverter.emailToMimeMessage(basicEmail("Simple Java Mail outbound interoperability")
						.withHTMLText("<p>independent verification</p>")
						.withAttachment("outbound.txt", "fixture".getBytes(StandardCharsets.UTF_8), "text/plain")
						.encryptWithOpenPgp(encryptionConfig)
						.buildEmail())));
	}

	private static byte[] resource(final String name) throws Exception {
		try (InputStream input = OpenPgpMimeTest.class.getClassLoader().getResourceAsStream(name)) {
			if (input == null) throw new AssertionError("Missing test resource: " + name);
			return readInputStreamToBytes(input);
		}
	}

    private static org.simplejavamail.api.email.EmailPopulatingBuilder basicEmail(final String body) {
        return SimpleJavaMail.fromDefaults().emailBuilder().startingBlank()
				.withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults(true).build())
                .from("sender@example.com")
                .withRecipients(new Recipient(null, "receiver@example.com", RecipientType.TO, null))
                .withSubject("OpenPGP test")
                .withPlainText(body);
    }

    private static OpenPgpSigningConfig signing(final TestKey key) {
        return OpenPgpSigningConfig.builder()
                .secretKeyRing(key.secretRing)
                .passphrase(PASSPHRASE)
                .build();
    }

    private static OpenPgpEncryptionConfig encryption(final TestKey key) {
        return OpenPgpEncryptionConfig.builder().addRecipientPublicKeyRing(key.publicRing).build();
    }

    private static OpenPgpReceiveConfig receiving(final TestKey key) {
        return OpenPgpReceiveConfig.builder()
                .addVerificationKeyRing(key.publicRing)
                .addDecryptionKeyRing(key.secretRing, PASSPHRASE)
                .build();
    }

    private static TestKey generateKey(final String userId) throws Exception {
		return generateKey(userId, SIGNING_AND_ENCRYPTION_KEY_FLAGS, new Date(), 0);
	}

	private static TestKey generateKeyWithSigningSubkey(final String userId) throws Exception {
		final PGPainless pgpainless = new PGPainless();
		final Passphrase passphrase = new Passphrase(PASSPHRASE.clone());
		try {
			final OpenPGPKey keyRing = pgpainless.buildKey()
					.setPrimaryKey(new KeySpecBuilder(RSA.withLength(RsaLength._2048),
							KeyFlag.CERTIFY_OTHER, KeyFlag.SIGN_DATA).build())
					.addSubkey(new KeySpecBuilder(RSA.withLength(RsaLength._2048), KeyFlag.SIGN_DATA).build())
					.addUserId(userId)
					.setPassphrase(passphrase)
					.build();
			final long signingSubkeyId = pgpainless.inspect(keyRing).getSigningSubkeys().stream()
					.filter(signingKey -> !signingKey.isPrimaryKey())
					.findFirst()
					.orElseThrow(() -> new AssertionError("Expected a signing subkey"))
					.getKeyIdentifier().getKeyId();
			return new TestKey(keyRing.getEncoded(), keyRing.toCertificate().getEncoded(), signingSubkeyId);
		} finally {
			passphrase.clear();
		}
	}

	private static TestKey generateKey(final String userId, final int keyFlags,
			final Date creationDate, final long validitySeconds) throws Exception {
        final KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        final KeyPair keyPair = generator.generateKeyPair();
		final JcaPGPKeyPair pgpKeyPair = new JcaPGPKeyPair(
				PublicKeyAlgorithmTags.RSA_GENERAL, keyPair, creationDate);
        final PGPDigestCalculator sha1 = new JcaPGPDigestCalculatorProviderBuilder().setProvider(BC)
                .build().get(HashAlgorithmTags.SHA1);
		final PGPSignatureSubpacketVector keyCapabilities = keyCapabilities(keyFlags, validitySeconds);
        final PGPKeyRingGenerator keyRingGenerator = new PGPKeyRingGenerator(
                PGPSignature.POSITIVE_CERTIFICATION,
                pgpKeyPair,
                userId,
                sha1,
				keyCapabilities,
                null,
                new JcaPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA256)
						.setProvider(BC),
                new JcePBESecretKeyEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256, sha1)
                        .setProvider(BC).build(PASSPHRASE));
        final PGPSecretKeyRing secretRing = keyRingGenerator.generateSecretKeyRing();
        final PGPPublicKeyRing publicRing = keyRingGenerator.generatePublicKeyRing();
		return new TestKey(encode(secretRing), encode(publicRing), publicRing.getPublicKey().getKeyID());
    }

	private static PGPSignatureSubpacketVector keyCapabilities(final int keyFlags,
			final long validitySeconds) {
		if (keyFlags == 0 && validitySeconds == 0) {
			return null;
		}
		final PGPSignatureSubpacketGenerator keyCapabilities = new PGPSignatureSubpacketGenerator();
		if (keyFlags != 0) {
			keyCapabilities.setKeyFlags(false, keyFlags);
		}
		if (validitySeconds > 0) {
			keyCapabilities.setKeyExpirationTime(false, validitySeconds);
		}
		return keyCapabilities.generate();
	}

    private static byte[] encode(final PGPSecretKeyRing keyRing) throws Exception {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        keyRing.encode(output);
        return output.toByteArray();
    }

    private static byte[] encode(final PGPPublicKeyRing keyRing) throws Exception {
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        keyRing.encode(output);
        return output.toByteArray();
    }

    private static byte[] replaceAscii(final byte[] bytes, final String expected, final String replacement) {
        final byte[] from = expected.getBytes(StandardCharsets.US_ASCII);
        final byte[] to = replacement.getBytes(StandardCharsets.US_ASCII);
        assertThat(to).hasSameSizeAs(from);
        final byte[] result = bytes.clone();
        for (int i = 0; i <= result.length - from.length; i++) {
            if (Arrays.equals(Arrays.copyOfRange(result, i, i + from.length), from)) {
                System.arraycopy(to, 0, result, i, to.length);
                return result;
            }
        }
        throw new AssertionError("Expected MIME text was not found");
    }

    private static byte[] tamperArmoredPayload(final byte[] messageBytes) throws IOException {
        final String serializedMessage = new String(messageBytes, StandardCharsets.US_ASCII);
        final String armorBeginMarker = "-----BEGIN PGP MESSAGE-----";
        final String armorEndMarker = "-----END PGP MESSAGE-----";
        final int armorStart = serializedMessage.indexOf(armorBeginMarker);
        final int armorEndMarkerStart = serializedMessage.indexOf(armorEndMarker, armorStart);
        if (armorStart < 0 || armorEndMarkerStart < 0) {
            throw new AssertionError("Expected armored OpenPGP payload was not found");
        }
        final int armorEnd = armorEndMarkerStart + armorEndMarker.length();
        final byte[] armoredPayload = serializedMessage.substring(armorStart, armorEnd)
                .getBytes(StandardCharsets.US_ASCII);
        final byte[] binaryPayload;
        try (InputStream decodedPayload = PGPUtil.getDecoderStream(new ByteArrayInputStream(armoredPayload))) {
            binaryPayload = readInputStreamToBytes(decodedPayload);
        }
        if (binaryPayload.length < 32) {
            throw new AssertionError("Expected a complete integrity-protected OpenPGP payload");
        }
        binaryPayload[binaryPayload.length - 10] ^= 0x01;

        final ByteArrayOutputStream rearmoredPayload = new ByteArrayOutputStream();
        try (ArmoredOutputStream armor = ArmoredOutputStream.builder()
                .setVersion("Simple Java Mail")
                .build(rearmoredPayload)) {
            armor.write(binaryPayload);
        }
        final String tamperedPayload = new String(rearmoredPayload.toByteArray(), StandardCharsets.US_ASCII);
        return (serializedMessage.substring(0, armorStart)
                + tamperedPayload
                + serializedMessage.substring(armorEnd)).getBytes(StandardCharsets.US_ASCII);
    }

    private static final class TestKey {
        final byte[] secretRing;
        final byte[] publicRing;
		final long keyId;

		private TestKey(final byte[] secretRing, final byte[] publicRing, final long keyId) {
            this.secretRing = secretRing;
            this.publicRing = publicRing;
			this.keyId = keyId;
        }
    }
}
