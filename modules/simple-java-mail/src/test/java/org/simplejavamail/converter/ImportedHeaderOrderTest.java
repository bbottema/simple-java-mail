package org.simplejavamail.converter;

import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import testutil.ConfigLoaderTestHelper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class ImportedHeaderOrderTest {

	private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
	private static final String SOURCE = "From: sender@example.org\r\nTo: reader@example.org\r\n"
			+ "Subject: Header order\r\nMIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n"
			+ "X-Step: first\r\nx-step: second\r\nX-Step: third\r\nX-STEP: first\r\nx-step:\r\n"
			+ "X-Unrelated: kept\r\n\r\nMessage body";

	@Test
	void copyingSerializationAndReconstructedExportRetainImportedHeaderOrder() throws Exception {
		final Email imported = MAIL.converter().fromEml(SOURCE).withFetchAttachmentData(true).toEmail();
		assertThat(imported.getFromRecipient().getAddress()).isEqualTo("sender@example.org");
		assertThat(imported.getPlainText()).isEqualTo("Message body");

		final Email copied = MAIL.emailBuilder().copying(imported).buildEmail();
		final Email restored = roundTrip(copied);

		assertHeaderFacts(imported);
		assertHeaderFacts(copied);
		assertHeaderFacts(restored);
		final MimeMessage exported = MAIL.converter().fromEmail(restored).toMimeMessage();
		assertThat(exported.getHeader("x-step")).containsExactly("first", "second", "third", "first", "");
		assertHeaderFacts(MAIL.converter().fromMimeMessage(exported).toEmail());
	}

	@Test
	void exactInspectionKeepsHeaderOrderWithoutChangingSourceBytes() {
		final byte[] source = (SOURCE + "\r\n").getBytes(UTF_8);
		final Email exact = MAIL.emailBuilder().startingFromExactEml(source)
				.withEnvelopeRecipients("reader@example.org").buildEmail();

		assertHeaderFacts(exact);
		assertThat(MAIL.converter().fromEmail(exact).toEmlBytes()).isEqualTo(source);
	}

	private static void assertHeaderFacts(final Email email) {
		assertThat(email.getHeaders().keySet().stream().filter(name -> name.regionMatches(true, 0, "X-", 0, 2)))
				.containsExactlyInAnyOrder("X-Step", "X-Unrelated");
		assertThat(email.getHeaders().get("x-sTEP")).containsExactly("first", "second", "third", "first", "");
		assertThat(email.getHeaders().get("X-Unrelated")).containsExactly("kept");
	}

	private static Email roundTrip(final Email email) throws Exception {
		final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream output = new ObjectOutputStream(bytes)) {
			output.writeObject(email);
		}
		try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
			return (Email) input.readObject();
		}
	}
}
