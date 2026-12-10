package org.simplejavamail.mailer;

import com.sanctionco.jmail.JMail;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import testutil.ConfigLoaderTestHelper;
import testutil.EmailHelper;
import testutil.TestMessages;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static java.nio.charset.StandardCharsets.UTF_8;

public class MailerHelperTest {

    @Test
    public void validate() {
        val email = addressedNotice()
                .fixingMessageId("<review@example.org>").withReplyTo("editor@example.org").withBounceTo("errors@example.org")
                .withDispositionNotificationTo("read@example.org").withReturnReceiptTo("receipts@example.org")
                .withHeader("X-Review", "pending").withHTMLText("<p>Please review.</p><img src='cid:review-badge'>")
                .withAttachment("review.txt", "Review notes".getBytes(UTF_8), "text/plain")
                .withEmbeddedImage("review-badge", TestMessages.meetingBadge(), "image/png").buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validate(email));
        assertThatNoException().isThrownBy(() -> MailerHelper.validate(email, JMail.strictValidator()));
        assertThatNoException().isThrownBy(() -> MailerHelper.scanForInjectionAttacks(email));

        val emailInvalidFrom = addressedNotice().from("invalid", "invalid").buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validate(emailInvalidFrom));
        assertThatThrownBy(() -> MailerHelper.validate(emailInvalidFrom, JMail.strictValidator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid FROM address: invalid");

        val emailMissingFrom = addressedNotice().clearFromRecipient().buildEmail();
        assertThatThrownBy(() -> MailerHelper.validate(emailMissingFrom, JMail.strictValidator()))
                .isInstanceOf(MailCompletenessException.class)
                .hasMessageContaining("Email is not valid: missing sender.");

        assertThatNoException().isThrownBy(() -> MailerHelper.validateLenient(emailMissingFrom, JMail.strictValidator()));
        assertThatNoException().isThrownBy(() -> MailerHelper.validateLenient(emailInvalidFrom));
        assertThatNoException().isThrownBy(() -> MailerHelper.validateLenient(emailInvalidFrom, JMail.strictValidator()));

        assertThatThrownBy(() -> MailerHelper.validateCompleteness(emailMissingFrom))
                .isInstanceOf(MailCompletenessException.class)
                .hasMessageContaining("Email is not valid: missing sender.");

        val emailMissingRecipients = addressedNotice().clearRecipients().buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateCompleteness(emailMissingRecipients))
                .isInstanceOf(MailCompletenessException.class)
                .hasMessageContaining("Email is not valid: missing recipients");

        assertThatNoException().isThrownBy(() -> MailerHelper.validateAddresses(emailMissingFrom, null));

        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidFrom, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid FROM address: invalid");
    }

    @Test
    public void validateAddresses() {
        // happy scenarios
        val happyEmail = addressedNotice().withReplyTo("editor@example.org").withBounceTo("errors@example.org").buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validateAddresses(happyEmail, JMail.validator()));

        val emailEmptyDispositionNotificationTo = addressedNotice().withDispositionNotificationTo().buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validateAddresses(emailEmptyDispositionNotificationTo, JMail.validator()));

        val emailEmptyReturnReceiptTo = addressedNotice().withReturnReceiptTo().buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validateAddresses(emailEmptyReturnReceiptTo, JMail.validator()));

        val emailWithEncodedWordInDisplayName = addressedNotice()
                .from("=?UTF-8?B?Sm9obiBEb2U=?=", "sender@example.com")
                .buildEmail();
        assertThatNoException().isThrownBy(() -> MailerHelper.validateAddresses(emailWithEncodedWordInDisplayName, JMail.validator()));

        // problem cases
        val emailInvalidBcc = addressedNotice().withRecipients(new Recipient("invalid", "invalid", BCC, null)).buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidBcc, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid BCC address: invalid");

        val emailInvalidCc = addressedNotice().withRecipients(new Recipient("invalid", "invalid", CC, null)).buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidCc, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid CC address: invalid");

        val emailInvalidTo = addressedNotice().withRecipients(new Recipient("invalid", "invalid", TO, null)).buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidTo, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid TO address: invalid");

        val emailInvalidToByDefault = addressedNotice().withRecipients(new Recipient(null, "invalid", null, null)).buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidToByDefault, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid TO address: invalid");

        val emailInvalidReplyTo = addressedNotice().withReplyTo("editor@example.org").withReplyTo("invalid", "invalid").buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidReplyTo, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid REPLY TO address: invalid");

        val emailInvalidBounceTo = addressedNotice().withBounceTo("invalid", "invalid").buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidBounceTo, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid BOUNCE TO address: invalid");

        val emailInvalidDispositionNotificationTo = addressedNotice().withDispositionNotificationTo("invalid", "invalid").buildEmail();
        assertThatThrownBy(() -> MailerHelper.validateAddresses(emailInvalidDispositionNotificationTo, JMail.validator()))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid \"Disposition Notification To\" address: invalid");
    }

    @Test
    public void validateAddressesRejectsEncodedWordsInAddressSpec() {
        val encodedWordAddress = "=?utf-8?q?=40evil.com=00?=@microsoft.com";

        assertThat(JMail.strictValidator().isValid(encodedWordAddress))
                .as("Sanity check that JMail rejects encoded words in address specs")
                .isFalse();

        assertThatThrownBy(() -> MailerHelper.validateAddresses(addressedNotice()
                .from(encodedWordAddress)
                .buildEmail(), null))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid FROM address: " + encodedWordAddress);

        assertThatThrownBy(() -> MailerHelper.validateAddresses(addressedNotice()
                .withRecipients(EmailHelper.parsedRecipients(null, true, TO, encodedWordAddress))
                .buildEmail(), null))
                .isInstanceOf(MailInvalidAddressException.class)
                .hasMessageContaining("Invalid TO address: " + encodedWordAddress);
    }

    @Test
    public void scanForInjectionAttack() {
        assertThatThrownBy(() -> MailerHelper.scanForInjectionAttacks(addressedNotice()
                .withSubject("hmm \n ee")
                .buildEmail()))
                .isInstanceOf(MailSuspiciousCRLFValueException.class)
                .hasMessageContaining("Suspected of injection attack, field: email.subject with suspicious value: hmm \\n ee");

        assertThatThrownBy(() -> MailerHelper.scanForInjectionAttacks(addressedNotice()
                .withHeader("m%0Aoo", "headerValue")
                .buildEmail()))
                .isInstanceOf(MailSuspiciousCRLFValueException.class)
                .hasMessageContaining("Suspected of injection attack, field: email.header.headerName with suspicious value: m%0Aoo");

        assertThatThrownBy(() -> MailerHelper.scanForInjectionAttacks(addressedNotice()
                .withHeader("headerName", "m\roo")
                .buildEmail()))
                .isInstanceOf(MailSuspiciousCRLFValueException.class)
                .hasMessageContaining("Suspected of injection attack, field: email.header.[headerName] with suspicious value: m\\roo");
    }

    @NotNull
    private static EmailPopulatingBuilder addressedNotice() {
        return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
                .from("Author", "author@example.org").to("Reader", "reader@example.org")
                .withSubject("Review request").withPlainText("Please review the proposal.");
    }
}
