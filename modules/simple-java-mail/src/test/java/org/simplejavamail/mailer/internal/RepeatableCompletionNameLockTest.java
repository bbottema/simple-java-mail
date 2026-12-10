package org.simplejavamail.mailer.internal;

import jakarta.mail.Message.RecipientType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import testutil.ConfigLoaderTestHelper;

import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.mailer.internal.LockedEmailConfigurationTest.locked;

class RepeatableCompletionNameLockTest {

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

    @ParameterizedTest
    // Keep every address field and both template sources, including both Reply-To paths.
    @CsvSource({"to,false", "cc,false", "replyto,false", "to,true", "bcc,true", "replyto,true"})
    void lockedNamesDoNotMakeTheSameTemplateRecipientAppearNewOnEveryPass(final String field, final boolean override) {
        final Email template = withRecipients(field, List.of(recipient(null, field))).buildEmail();
        final EmailGovernanceImpl governance = governance(field, override ? null : template, override ? template : null);
        final Email once = governance.produceEmailApplyingDefaultsAndOverrides(null);
        final Email twice = governance.produceEmailApplyingDefaultsAndOverrides(once);
        final Email threeTimes = governance.produceEmailApplyingDefaultsAndOverrides(twice);

        assertThat(recipients(once, field)).containsExactly(recipient("Company", field));
        assertThat(recipients(twice, field)).containsExactlyElementsOf(recipients(once, field));
        assertThat(recipients(threeTimes, field)).containsExactlyElementsOf(recipients(once, field));
        assertThat(recipients(template, field).get(0).getName()).isNull();
    }

    @Test
    void comparisonsUseTheLockedNameButPreserveSuppliedOccurrencesCertificatesAndNotificationPreferences() {
        final List<String> fields = List.of("to", "cc", "bcc");
        final List<Recipient> suppliedRecipients = new ArrayList<>();
        final List<Recipient> templateRecipients = new ArrayList<>();
        final Map<RecipientType, List<Recipient>> expectedRecipients = new LinkedHashMap<>();
        for (final String field : fields) {
            final Recipient supplied = recipient(lockedName(field), field);
            final Recipient unnamed = recipient(null, field);
            final X509Certificate certificate = mock(X509Certificate.class);
            final Recipient certified = new Recipient(null, unnamed.getAddress(), unnamed.getType(), certificate);
            final Recipient notified = new Recipient(null, unnamed.getAddress(), unnamed.getType(), null, List.of(FAILURE));
            suppliedRecipients.addAll(List.of(supplied, supplied));
            templateRecipients.addAll(List.of(unnamed, certified, notified));
            expectedRecipients.put(supplied.getType(), List.of(supplied, supplied,
                    new Recipient(lockedName(field), unnamed.getAddress(), unnamed.getType(), certificate),
                    new Recipient(lockedName(field), unnamed.getAddress(), unnamed.getType(), null, List.of(FAILURE))));
        }
        final Email input = mail.emailBuilder().startingBlank().withRecipients(suppliedRecipients).buildEmail();
        final Email defaults = mail.emailBuilder().startingBlank().withRecipients(templateRecipients).buildEmail();
        final EmailGovernanceImpl governance = governance(nameLocks(fields), defaults, null);

        final Email completed = governance.produceEmailApplyingDefaultsAndOverrides(input);
        final Email repeated = governance.produceEmailApplyingDefaultsAndOverrides(completed);

        assertThat(completed.getRecipients()).hasSize(fields.size() * 4);
        assertThat(repeated.getRecipients()).hasSize(fields.size() * 4);
        assertThat(input.getRecipients()).hasSize(fields.size() * 2);
        for (final Map.Entry<RecipientType, List<Recipient>> expected : expectedRecipients.entrySet()) {
            final RecipientType role = expected.getKey();
            assertThat(completed.getRecipients()).filteredOn(recipient -> recipient.getType() == role)
                    .as("completed %s", role).containsExactlyElementsOf(expected.getValue());
            assertThat(repeated.getRecipients()).filteredOn(recipient -> recipient.getType() == role)
                    .as("repeated %s", role).containsExactlyElementsOf(expected.getValue());
            final Recipient supplied = expected.getValue().get(0);
            assertThat(input.getRecipients()).filteredOn(recipient -> recipient.getType() == role)
                    .as("supplied %s", role).containsExactly(supplied, supplied);
        }
    }

    @Test
    void replyToSuppliedDuplicatesSurviveNameCompletion() {
        final Recipient supplied = recipient("Company", "replyto");
        final Email input = withRecipients("replyto", List.of(supplied, supplied)).buildEmail();
        final Email defaults = withRecipients("replyto", List.of(recipient(null, "replyto"))).buildEmail();
        final EmailGovernanceImpl governance = governance("replyto", defaults, null);

        final Email completed = governance.produceEmailApplyingDefaultsAndOverrides(input);

        assertThat(completed.getReplyToRecipients()).containsExactly(supplied, supplied);
        assertThat(governance.produceEmailApplyingDefaultsAndOverrides(completed).getReplyToRecipients()).containsExactly(supplied, supplied);
    }

    @Test
    void unnamedAndExplicitlyLockedTemplateValuesContributeOnlyOneEffectiveRecipient() {
        final List<String> addressFields = List.of("to", "cc", "bcc");
        final Email defaults = repeatedTemplate(addressFields);
        final Email overrides = repeatedTemplate(addressFields);
        final Email completed = governance(nameLocks(List.of("to", "cc", "bcc", "replyto")), defaults, overrides)
                .produceEmailApplyingDefaultsAndOverrides(null);

        assertThat(completed.getRecipients()).containsExactlyInAnyOrder(
                recipient(lockedName("to"), "to"), recipient(lockedName("cc"), "cc"), recipient(lockedName("bcc"), "bcc"));
        assertThat(completed.getReplyToRecipients()).containsExactly(recipient(lockedName("replyto"), "replyto"));
    }

    private Email repeatedTemplate(final List<String> addressFields) {
        final List<Recipient> addresses = new ArrayList<>();
        for (final String field : addressFields) {
            addresses.addAll(List.of(recipient(null, field), recipient(lockedName(field), field)));
        }
        return mail.emailBuilder().startingBlank().withRecipients(addresses)
                .withReplyTo(List.of(recipient(null, "replyto"), recipient(lockedName("replyto"), "replyto")))
                .buildEmail();
    }

    private static Map<String, String> nameLocks(final List<String> fields) {
        final Map<String, String> locks = new HashMap<>();
        for (final String field : fields) {
            locks.put("defaults." + field + ".name", lockedName(field));
        }
        return locks;
    }

    private static String lockedName(final String field) {
        return "Company " + field;
    }

    @ParameterizedTest
    // Keep every address field and both template sources, including both Reply-To paths.
    @CsvSource({"to,false", "cc,false", "replyto,false", "to,true", "bcc,true", "replyto,true"})
    void explicitTemplateConflictsStillFailWhenOrdinaryTemplatesAreSuppressed(final String field, final boolean override) {
        final Email conflictingTemplate = withRecipients(field, List.of(recipient("Other", field))).buildEmail();
        final Email supplied = withRecipients(field, List.of(recipient("Company", field)))
                .withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().ignoringOverrides().build()).buildEmail();
        final EmailGovernanceImpl governance = governance(field, override ? null : conflictingTemplate, override ? conflictingTemplate : null);

        assertThatThrownBy(() -> governance.produceEmailApplyingDefaultsAndOverrides(supplied))
                .hasMessageContaining("locked.defaults." + field + ".name");
    }

    @ParameterizedTest
    @ValueSource(strings = {"to", "cc", "bcc", "replyto"})
    void explicitSubmittedNameConflictsStillFail(final String field) {
        final Email template = withRecipients(field, List.of(recipient(null, field))).buildEmail();
        final Email supplied = withRecipients(field, List.of(recipient("Other", field))).buildEmail();

        assertThatThrownBy(() -> governance(field, template, null).produceEmailApplyingDefaultsAndOverrides(supplied))
                .hasMessageContaining("locked.defaults." + field + ".name");
    }

    @Test
    void visibleRecipientNameLocksDoNotChangeEnvelopeOverrideIdentity() {
        final Recipient unnamed = recipient(null, "to");
        final Recipient named = recipient("Company", "to");
        final Email template = mail.emailBuilder().startingBlank().withOverrideReceivers(unnamed, named).buildEmail();
        final EmailGovernanceImpl governance = governance("to", template, null);

        final Email completed = governance.produceEmailApplyingDefaultsAndOverrides(null);

        assertThat(completed.getOverrideReceivers()).containsExactly(unnamed, named);
        assertThat(governance.produceEmailApplyingDefaultsAndOverrides(completed).getOverrideReceivers()).containsExactly(unnamed, named);
    }

    @Test
    void traversedNameLocksAlsoParticipateInSelectedMembersRecipientComparison() throws Exception {
        final SimpleJavaMail lockedMail = locked(Map.of("defaults.to.name", "Company", "defaults.replyto.name", "Company"));
        final Email selectedTemplate = withRecipients("to", List.of(recipient(null, "to")))
                .withReplyTo("reply@example.org").buildEmail();
        try (MailerImpl initiator = (MailerImpl) lockedMail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
                MailerImpl selected = (MailerImpl) mail.mailerBuilder().withTransportModeLoggingOnly(true)
                        .withEmailDefaults(selectedTemplate).buildMailer()) {
            final Email input = mail.emailBuilder().startingBlank().from("sender@example.org").withPlainText("body").buildEmail();
            final Email once = initiator.prepareSelectedEmail(input, selected, List.of(initiator));
            final Email twice = initiator.prepareSelectedEmail(once, selected, List.of(initiator));

            assertThat(once.getToRecipients()).containsExactly(recipient("Company", "to"));
            assertThat(twice.getToRecipients()).containsExactlyElementsOf(once.getToRecipients());
            assertThat(twice.getReplyToRecipients()).containsExactlyElementsOf(once.getReplyToRecipients());
        }
    }

    private EmailPopulatingBuilder withRecipients(final String field, final List<Recipient> recipients) {
        final EmailPopulatingBuilder builder = mail.emailBuilder().startingBlank();
        return field.equals("replyto") ? builder.withReplyTo(recipients) : builder.withRecipients(recipients);
    }

    private static List<Recipient> recipients(final Email email, final String field) {
        return field.equals("replyto") ? email.getReplyToRecipients() : email.getRecipients();
    }

    private static Recipient recipient(final String name, final String field) {
        return new Recipient(name, "a@example.org", field.equals("replyto") ? null
                : field.equals("to") ? RecipientType.TO : field.equals("cc") ? RecipientType.CC : RecipientType.BCC, null);
    }

    private static EmailGovernanceImpl governance(final String field, final Email defaults, final Email overrides) {
        return governance(Map.of("defaults." + field + ".name", "Company"), defaults, overrides);
    }

    private static EmailGovernanceImpl governance(final Map<String, String> locks, final Email defaults, final Email overrides) {
        final SimpleJavaMail factory = locked(locks);
        return new EmailGovernanceImpl(factory.getConfig(), factory.emailBuilder(), null, defaults, overrides, null);
    }
}
