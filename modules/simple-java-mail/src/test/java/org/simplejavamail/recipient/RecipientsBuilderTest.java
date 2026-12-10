package org.simplejavamail.recipient;

import org.simplejavamail.recipient.internal.RecipientsBuilderImpl;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.email.Recipient;

import java.security.cert.X509Certificate;
import java.util.Collection;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

public class RecipientsBuilderTest {

    @Test
    public void buildRecipientsKeepsAnImmutableOrderedListOfFixedAndDefaultNames() {
        final RecipientsBuilderImpl builder = new RecipientsBuilderImpl();
        builder.withRecipientsWithDefaultName("Default", TO, "Alice <alice@example.com>", "bob@example.com")
                .withRecipientsWithFixedName("Fixed", CC, "Carol <carol@example.com>", "dave@example.com")
                .withRecipient("first@example.com", TO);
        final Collection<Recipient> recipients = builder.buildRecipients();
        builder.withRecipient("later@example.com", TO);

        assertThat(recipients).containsExactly(
                new Recipient("Alice", "alice@example.com", TO, null),
                new Recipient("Default", "bob@example.com", TO, null),
                new Recipient("Fixed", "carol@example.com", CC, null),
                new Recipient("Fixed", "dave@example.com", CC, null),
                new Recipient(null, "first@example.com", TO, null));
        assertThatThrownBy(() -> recipients.add(new Recipient(null, "third@example.com", TO, null)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    public void buildRecipients_preservesRecipientSmimeCertificates() {
        X509Certificate certificate = mock(X509Certificate.class);

        Collection<Recipient> recipients = new RecipientsBuilderImpl()
                .withRecipients(singletonList(new Recipient("Archive", "archive@example.com", TO, certificate)), BCC)
                .buildRecipients();

        assertThat(recipients).containsExactly(new Recipient("Archive", "archive@example.com", BCC, certificate));
    }

    @Test
    public void buildRecipientsAppliesTheSelectedCertificatePolicy() {
        final X509Certificate defaultCertificate = mock(X509Certificate.class);
        final X509Certificate fixedCertificate = mock(X509Certificate.class);
        final X509Certificate recipientCertificate = mock(X509Certificate.class);
        final Recipient alice = new Recipient("Alice", "alice@example.com", TO, recipientCertificate);
        final Recipient bobWithDefaultCertificate = new Recipient("Bob", "bob@example.com", TO, defaultCertificate);
        final RecipientsBuilderImpl builder = new RecipientsBuilderImpl();
        builder.withDefaultSmimeCertificate(defaultCertificate)
                .withRecipient(alice)
                .withRecipient("Bob", "bob@example.com", TO);

        assertThat(builder.buildRecipients()).containsExactly(alice, bobWithDefaultCertificate);
        assertThat(builder.withFixedSmimeCertificate(fixedCertificate).buildRecipients()).containsExactly(
                new Recipient("Alice", "alice@example.com", TO, fixedCertificate),
                new Recipient("Bob", "bob@example.com", TO, fixedCertificate));

        builder.withFixedSmimeCertificate(fixedCertificate).withDefaultSmimeCertificate(defaultCertificate);
        assertThat(builder.buildRecipients()).containsExactly(alice, bobWithDefaultCertificate);
        assertThat(builder.clearingSmimeCertificates().buildRecipients()).containsExactly(
                new Recipient("Alice", "alice@example.com", TO, null),
                new Recipient("Bob", "bob@example.com", TO, null));
    }
}
