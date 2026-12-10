package org.simplejavamail.converter;

import jakarta.activation.DataSource;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.converter.internal.EmailConverterException;
import org.simplejavamail.internal.util.JakartaMailImplementation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConverterExportFailureTest {

	private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

	@Test
	void mimeExportFormatsRetainTheBodyAfterAnAttachmentReadFailure() {
		final IOException failure = new IOException("attachment storage is offline");
		final Email email = mail.emailBuilder().startingBlank().from("sender@example.org")
				.withRecipients(mail.recipientBuilder().to(null, "reader@example.org")).withPlainText("body")
				.withAttachment("invoice.pdf", unavailableAttachment(failure)).buildEmail();


		final Email restoredFromBytes = mail.converter().fromEml(mail.converter().fromEmail(email).toEmlBytes()).toEmail();
		assertRecoveredBody(restoredFromBytes, email);

		final Email restoredFromText = mail.converter().fromEml(mail.converter().fromEmail(email).toEml()).toEmail();
		assertRecoveredBody(restoredFromText, email);
	}

	private static void assertRecoveredBody(final Email restored, final Email email) {
		assertThat(restored.getPlainText()).contains("body");
		assertThat(restored.getAttachments()).isEmpty();
		assertThat(email.getAttachments()).hasSize(1);
	}

	@Test
	void retainsMessagingFailureWhenSerializingMimeToEml() {
		final MessagingException failure = new MessagingException("source content cannot be serialized");
		final MimeMessage broken = new MimeMessage(JakartaMailImplementation.createSession(new Properties())) {
			@Override
			public void writeTo(final OutputStream output) throws MessagingException {
				throw failure;
			}
		};
		assertThatThrownBy(() -> EmailConverter.mimeMessageToEMLByteArray(broken))
				.isInstanceOf(EmailConverterException.class).hasMessageContaining("EML").hasCause(failure);
		assertThatThrownBy(() -> EmailConverter.mimeMessageToEML(broken))
				.isInstanceOf(EmailConverterException.class).hasMessageContaining("EML").hasCause(failure);
	}

	private static DataSource unavailableAttachment(final IOException failure) {
		return new DataSource() {
			@Override
			public InputStream getInputStream() throws IOException {
				throw failure;
			}

			@Override
			public OutputStream getOutputStream() {
				throw new UnsupportedOperationException();
			}

			@Override
			public String getContentType() {
				return "application/pdf";
			}

			@Override
			public String getName() {
				return "invoice.pdf";
			}
		};
	}
}
