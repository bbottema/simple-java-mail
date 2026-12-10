package org.simplejavamail.email.internal;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.config.ConfigKeys;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.ConfigLoader.Property;
import org.simplejavamail.api.SimpleJavaMail;
import testutil.ConfigLoaderTestHelper;
import testutil.TestMessages;

import java.util.Properties;

import static demo.ResourceFolderHelper.determineResourceFolder;
import static org.assertj.core.api.Assertions.assertThat;

public class EmailPopulatingBuilderUsingDefaultsFromPropertyFileTest {
	@Test
	public void propertyFileDraftKeepsStandardAndExplicitOptionalChoices() {
		final SimpleJavaMail factory = withFixedPropertyPath(Property.SMIME_ENCRYPTION_CERTIFICATE);
		assertThat(factory.getConfig().get(ConfigKeys.DEFAULT_SUBJECT)).isEqualTo("Default Subject");
		final EmailPopulatingBuilder builder = TestMessages.meetingCancellation(factory);
		final Email draft = builder.buildEmail();

		assertThat(draft.getSubject()).isEqualTo("Planning cancelled");
		assertThat(draft.getPlainText()).isEqualTo(TestMessages.CANCELLATION_TEXT);
		assertThat(draft.getHTMLText()).isEqualTo(TestMessages.CANCELLATION_HTML);
		assertThat(draft.getFromRecipient().getAddress()).isEqualTo("planning@example.test");
		assertThat(draft.getRecipients()).extracting(Recipient::getAddress).containsExactly("attendee@example.test");
		assertThat(draft.getAttachments()).extracting(AttachmentResource::getName).containsExactly("agenda.txt", "venue.txt", "agenda-copy");
		assertThat(draft.getEmbeddedImages()).extracting(AttachmentResource::getName).containsExactly("organizer", "host");
		assertThat(draft.getReplyToRecipients()).isEmpty();
		assertThat(draft.getBounceToRecipient()).isNull();
		assertThat(draft.getContentTransferEncoding()).isNull();
		assertThat(draft.getSmimeSigningConfig()).isNull();
		assertThat(draft.getSmimeEncryptionConfig()).isNull();
		assertThat(draft.getUseDispositionNotificationTo()).isNull();
		assertThat(draft.getUseReturnReceiptTo()).isNull();
		assertThat(draft.getDispositionNotificationToRecipients()).isEmpty();
		assertThat(draft.getReturnReceiptToRecipients()).isEmpty();

		final Email explicit = builder.withReplyTo("Editor", "editor@example.test")
				.withBounceTo("Errors", "errors@example.test")
				.withDispositionNotificationTo("read@example.test")
				.withReturnReceiptTo("Receipt desk", "receipts@example.test")
				.withHeader("X-Team", "Release").withHeader("X-Tag", "review")
				.withHeader("X-Tag", "review").withHeader("X-Tag", "approved").buildEmail();
		assertThat(explicit.getReplyToRecipients()).containsExactly(new Recipient("Editor", "editor@example.test", null, null));
		assertThat(explicit.getBounceToRecipient()).isEqualTo(new Recipient("Errors", "errors@example.test", null, null));
		assertThat(explicit.getUseDispositionNotificationTo()).isTrue();
		assertThat(explicit.getDispositionNotificationToRecipients()).containsExactly(new Recipient(null, "read@example.test", null, null));
		assertThat(explicit.getUseReturnReceiptTo()).isTrue();
		assertThat(explicit.getReturnReceiptToRecipients()).containsExactly(new Recipient("Receipt desk", "receipts@example.test", null, null));
		assertThat(explicit.getHeaders().get("X-Team")).containsExactly("Release");
		assertThat(explicit.getHeaders().get("X-Tag")).containsExactly("review", "approved");
		assertThat(explicit.getAttachments()).containsExactlyElementsOf(draft.getAttachments());
		assertThat(explicit.getEmbeddedImages()).containsExactlyElementsOf(draft.getEmbeddedImages());
		assertThat(draft.getHeaders()).doesNotContainKeys("X-Team", "X-Tag");
	}

	@SuppressWarnings("SameParameterValue")
	private SimpleJavaMail withFixedPropertyPath(@NotNull final Property property) {
		final String originalProperty = (String) ConfigLoaderTestHelper.defaultConfig().asMap().get(property);
		final Properties properties = new Properties();
		properties.put(property.key(), determineResourceFolder("simple-java-mail").replace("src", "") + originalProperty);
		return SimpleJavaMail.withConfig(ConfigLoader.builder()
				.withConfig(ConfigLoaderTestHelper.defaultConfig())
				.withProperties("test path correction", properties)
				.load());
	}
}
