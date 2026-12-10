package org.simplejavamail.email.internal;

import org.simplejavamail.api.email.config.ImageResolutionConfig;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import lombok.val;
import org.junit.jupiter.api.Test;
import jakarta.activation.DataSource;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.CalendarMethod;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailAssert;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.SimpleJavaMail;
import testutil.ConfigLoaderTestHelper;
import testutil.EmailHelper;
import testutil.TestMessages;

import java.io.IOException;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Random;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.DELAY;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption.HEADERS_ONLY;

public class EmailStartingBuilderImplTest {

	@SuppressWarnings("deprecation")
	@Test
	public void testCopying() {
		val email1 = TestMessages.meetingCancellation(SimpleJavaMail.fromDefaults())
				.fixingMessageId("copy-source").fixingSentDate(Date.from(Instant.parse("2025-03-17T09:30:00Z")))
				.withReplyTo("coordinator@example.org").withBounceTo("errors@example.org")
				.withDispositionNotificationTo("read@example.org").withReturnReceiptTo("Receipts", "receipts@example.org")
				.withHeader("X-Team", "Planning").withHeader("X-Tag", "review").withHeader("X-Tag", "release")
				.signWithDomainKey(DkimConfig.builder()
						.dkimPrivateKeyData("dummykey")
						.dkimSigningDomain("moo.com")
						.dkimSelector("selector")
						.build())
				.buildEmailCompletedWithDefaultsAndOverrides();

		((InternalEmail) email1).setUserProvidedEmail(null);

		val email2 = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder()
				.copying(email1)
				.withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().ignoringOverrides().build())
				.buildEmail();

		assertThat(email2).isEqualTo(email1);
	}

	@Test
	public void copyingSelectedResourcesPreservesOccurrencesWithoutReadingContent() throws Exception {
		final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final DataSource source = mock(DataSource.class);
		when(source.getInputStream()).thenThrow(new IOException("Borrowed content must not be consumed while copying"));
		final AttachmentResource resource = AttachmentResource.builder().withName("shared.txt").withDataSource(source).build();
		final Email original = mail.emailBuilder().startingBlank().withPlainText("selected body")
				.withAttachments(List.of(resource, resource, resource)).withEmbeddedImages(List.of(resource, resource, resource)).buildEmail();
		Email copy = original;

		for (int i = 0; i < 3; i++) {
			copy = mail.emailBuilder().copying(copy).buildEmail();
			assertThat(copy.getAttachments()).containsExactly(resource, resource, resource);
			assertThat(copy.getEmbeddedImages()).containsExactly(resource, resource, resource);
			assertThat(copy.getPlainText()).isEqualTo("selected body");
		}
		assertThat(original.getAttachments()).containsExactly(resource, resource, resource);
		verify(source, never()).getInputStream();
	}

	@Test
	public void testCopyingCompleteAndEquals() {

		Email fullyPopulatedEmail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder()
				.startingBlank()
				.withRecipients(EmailHelper.parsedRecipients("mr moo to", true, TO, "mr@moo.com"))
				.withRecipients(EmailHelper.parsedRecipients("mr moo cc", true, CC, "mr@moo.com"))
				.withRecipients(EmailHelper.parsedRecipients("mr moo bcc", true, BCC, "mr@moo.com"))
				.withAttachment("mooxt", "attachment content".getBytes(), "text/plain")
				.withEmbeddedImage("mooxt", "attachment content".getBytes(), "text/plain")
				.withBounceTo("bounce@bouncy.com")
				.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotification(HEADERS_ONLY, FAILURE, DELAY).build())
				.withDispositionNotificationTo("noti@notify.com")
				.withHeader("header 1", "value 1")
				.withHeader("header 2", new Random())
				.withPlainText("blahblah plain text")
				.withHTMLText("blahblah dynamically embedded image <img src='/test-dynamicembedded-image/excellent.png'>")
				.withCalendarText(CalendarMethod.COUNTER, "Calendar text")
				.withReplyTo("reply@to.com")
				.withSubject("mooject")
				.withReturnReceiptTo("RECEIPT@moo.com")
				.signWithDomainKey(DkimConfig.builder()
						.dkimPrivateKeyData("dkim_key")
						.dkimSigningDomain("dkim_domain")
						.dkimSelector("dkim_selector")
						.build())
				.from("it's a me! <mario@moo.com>")
				.fixingMessageId("id123")
				.fixingSentDate(new Date())
				// auto resolution for embedded images
				.withImageResolutionConfig(ImageResolutionConfig.builder().withEmbeddedImageBaseDir("moo").withEmbeddedImageBaseUrl("http://moo.moomoo.shmoo").withEmbeddedImageBaseClassPath("moo").withEmbeddedImageAutoResolutionForClassPathResources(true).withEmbeddedImageAutoResolutionForURLs(true).withEmbeddedImageAutoResolutionForFiles(true).allowingEmbeddedImageOutsideBaseClassPath(true).allowingEmbeddedImageOutsideBaseDir(true).allowingEmbeddedImageOutsideBaseUrl(true).embeddedImageAutoResolutionMustBeSuccesful(true).build())
				.buildEmail();

		Email copiedEmail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder()
				.copying(fullyPopulatedEmail)
				.buildEmail();

		EmailAssert.assertThat(copiedEmail).isEqualTo(fullyPopulatedEmail);
		assertThat(copiedEmail).isEqualToComparingFieldByFieldRecursively(fullyPopulatedEmail);
		assertThat(copiedEmail.getDeliveryStatusNotification())
				.isEqualTo(DeliveryStatusNotification.of(HEADERS_ONLY, FAILURE, DELAY));
	}
}
