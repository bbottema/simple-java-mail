package org.simplejavamail.converter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailAssert;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EmailSourceProperty;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.outlook.OutlookEmailConversionResult;
import org.simplejavamail.mailer.MailCompletenessException;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.OpenPgpModule;
import org.simplejavamail.internal.modules.SMIMEModule;
import testutil.ConfigLoaderTestHelper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.internal.util.MiscUtil.normalizeNewlines;

class OutlookMissingSenderTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    @TempDir Path directory;

    @ParameterizedTest
    @MethodSource("missingSendersAndRoutes")
    void missingSenderRemainsAbsentThroughImportCopyAndSerialization(final String fixture, final Route route) throws Exception {
        final byte[] bytes = fixture(fixture);
        final Path path = directory.resolve("source.msg");
        Files.write(path, bytes);
        final Email imported = route.read(path, bytes);
        assertThat(imported.getSubject()).isEqualTo(fixture.startsWith("SMIME")
                ? "Invio messaggio SMIME (signed and clear text)" : "MSG Test File");
        assertThat(imported.getPlainText()).isNotEmpty();
        assertThat(imported.getRecipients()).isNotEmpty();
        final boolean unsentDraft = fixture.equals("unsent draft.msg");
        if (unsentDraft) {
            assertThat(imported.getRecipients()).hasSize(1);
            EmailAssert.assertThat(imported).hasOnlyRecipients(
                    new Recipient("time2talk@online-convert.com", "time2talk@online-convert.com", TO, null));
            assertThat(imported.getAttachments()).isEmpty();
            assertThat(normalizeNewlines(imported.getHTMLText())).isNotEmpty();
        }
        // Keep the draft snapshots on one borrowed stream and one owned file route.
        final boolean verifySnapshots = !unsentDraft || route == Route.FLUENT_STREAM || route == Route.STATIC_FILE;
        assertMissingSenderHistory(imported, fixture, route, verifySnapshots);
    }

    @Test
    void lastModifierRemainsNativeMetadataWhenSenderIsMissing() throws Exception {
        final String fixture = "chinese message.msg";
        final Path path = directory.resolve("source.msg");
        Files.write(path, fixture(fixture));
        final OutlookEmailConversionResult result = EmailConverter.outlookMsgToEmailBuilderWithOutlookData(path.toFile());
        assertThat(result.getOutlookMessageData().getLastModifierName()).isEqualTo("haozl@Ctrip.com");
        assertMissingSenderHistory(result.buildEmail(), fixture, Route.STATIC_METADATA_FILE, true);
    }

    private static void assertMissingSenderHistory(final Email imported, final String fixture, final Route route,
            final boolean verifySnapshots) throws Exception {
        final List<Email> views = verifySnapshots
                ? Arrays.asList(imported, MAIL.emailBuilder().copying(imported).buildEmail(), serializedCopy(imported))
                : List.of(imported);
        for (final Email email : views) {
            assertThat(email.getFromRecipient()).as("%s via %s", fixture, route).isNull();
            assertThat(email.getSubject()).isEqualTo(imported.getSubject());
            assertThat(email.getPlainText()).isEqualTo(imported.getPlainText());
            assertThat(email.getHTMLText()).isEqualTo(imported.getHTMLText());
            assertThat(email.getRecipients()).isEqualTo(imported.getRecipients());
            assertThat(email.getAttachments()).hasSize(imported.getAttachments().size());
            assertThat(email.getSourceData().getOrigin().getReference()).isEqualTo(imported.getSourceData().getOrigin().getReference());
            if (fixture.startsWith("SMIME")) {
                assertThat(email.getSourceData().getProperties()).anySatisfy(property -> {
                    assertThat(property.getName()).isEqualTo("0x0042");
                    assertThat(property.getValue()).isEqualTo("Alessandro Gasparini");
                });
                assertThat(email.getInspection().getSmime().getSignatures()).anySatisfy(signature ->
                        assertThat(signature.getSignerName()).contains("shatzing5@outlook.com"));
            }
            if (fixture.startsWith("chinese")) {
                assertThat(email.getSourceData().getProperties()).extracting(EmailSourceProperty::getValue).contains("haozl@Ctrip.com");
            }
        }
    }

    static Stream<Arguments> missingSendersAndRoutes() {
        // The draft anchors every route; distinct native metadata uses the shared stream reader.
        return Stream.concat(
                Arrays.stream(Route.values()).map(route -> Arguments.of("unsent draft.msg", route)),
                Stream.of(Arguments.of("SMIME (signed and clear text).msg", Route.FLUENT_METADATA_STREAM)));
    }

    @Test
    void staticFileRetainsTheSenderAddressAndName() throws Exception {
        final byte[] bytes = fixture("simple email with TO and CC.msg");
        final Path path = directory.resolve("source.msg");
        Files.write(path, bytes);
        final Email email = Route.STATIC_FILE.read(path, bytes);
        assertThat(email.getFromRecipient().getAddress()).isEqualTo("elias.laugher@gmail.com");
        assertThat(email.getFromRecipient().getName()).isEqualTo("Elias Laugher");
        assertThat(email.getPlainText()).contains("Just a test to get an email with one cc recipient.");
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingSenderDoesNotRequireOptionalProtectionModules() throws Exception {
        final Field disabledModules = ModuleLoader.class.getDeclaredField("FORCED_DISABLED_MODULES");
        disabledModules.setAccessible(true);
        final Set<Class<?>> disabled = (Set<Class<?>>) disabledModules.get(null);
        final boolean smimeAdded = disabled.add(SMIMEModule.class);
        final boolean openPgpAdded = disabled.add(OpenPgpModule.class);
        try {
            final Email imported = MAIL.converter().fromOutlookMsg(new ByteArrayInputStream(fixture("unsent draft.msg"))).toEmail();
            assertThat(imported.getFromRecipient()).isNull();
            assertThat(imported.getSubject()).isEqualTo("MSG Test File");
            assertThat(imported.getPlainText()).isNotEmpty();
        } finally {
            if (smimeAdded) disabled.remove(SMIMEModule.class);
            if (openPgpAdded) disabled.remove(OpenPgpModule.class);
        }
    }

    @Test
    void outgoingPreparationRequiresAnExplicitOrGovernedSender() throws Exception {
        final Email imported = MAIL.converter().fromOutlookMsg(new ByteArrayInputStream(fixture("unsent draft.msg"))).toEmail();
        final Email supplied = MAIL.emailBuilder().copying(imported).from("Archive", "archive@example.org").buildEmail();
        final Email defaults = MAIL.emailBuilder().startingBlank().from("Default", "default@example.org").buildEmail();
        final Email overrides = MAIL.emailBuilder().startingBlank().from("Override", "override@example.org").buildEmail();
        final EmailPopulatingBuilder draft = MAIL.emailBuilder().copying(imported);
        final Email allowingDefaults = draft.withTemplateOptions(draft.getTemplateOptions().toBuilder().resetIgnoreDefaults().build()).buildEmail();
        try (Mailer ordinary = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
                Mailer defaulted = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).withEmailDefaults(defaults).buildMailer();
                Mailer overridden = MAIL.mailerBuilder().withTransportModeLoggingOnly(true).withEmailOverrides(overrides).buildMailer()) {
            assertThatThrownBy(() -> ordinary.rehearse(imported, false)).isInstanceOf(MailCompletenessException.class).hasMessageContaining("missing sender");
            assertThat(ordinary.rehearse(supplied, false).getEffectiveEmail().getFromRecipient().getAddress()).isEqualTo("archive@example.org");
            assertThatThrownBy(() -> defaulted.rehearse(imported, false)).isInstanceOf(MailCompletenessException.class).hasMessageContaining("missing sender");
            assertThat(defaulted.rehearse(allowingDefaults, false).getEffectiveEmail().getFromRecipient().getAddress()).isEqualTo("default@example.org");
            assertThat(overridden.rehearse(imported, false).getEffectiveEmail().getFromRecipient().getAddress()).isEqualTo("override@example.org");
        }
        assertThat(imported.getFromRecipient()).isNull();
        assertThat(imported.isIgnoreDefaults()).isTrue();
    }

    private static byte[] fixture(final String name) throws Exception {
        try (InputStream input = OutlookMissingSenderTest.class.getResourceAsStream("/test-messages/" + name)) {
            return input.readAllBytes();
        }
    }

    private static Email serializedCopy(final Email email) throws Exception {
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream output = new ObjectOutputStream(bytes)) { output.writeObject(email); }
        try (ObjectInputStream input = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) { return (Email) input.readObject(); }
    }

    enum Route {
        FLUENT_PATH { @Override Email read(Path path, byte[] bytes) { return MAIL.converter().fromOutlookMsg(path).toEmail(); } },
        FLUENT_STREAM { @Override Email read(Path path, byte[] bytes) { return MAIL.converter().fromOutlookMsg(new ByteArrayInputStream(bytes)).toEmail(); } },
        FLUENT_METADATA_PATH { @Override Email read(Path path, byte[] bytes) { return MAIL.converter().fromOutlookMsg(path).toEmailBuilderWithOutlookData().buildEmail(); } },
        FLUENT_METADATA_STREAM { @Override Email read(Path path, byte[] bytes) { return MAIL.converter().fromOutlookMsg(new ByteArrayInputStream(bytes)).toEmailBuilderWithOutlookData().buildEmail(); } },
        STATIC_FILE { @Override Email read(Path path, byte[] bytes) { return EmailConverter.outlookMsgToEmail(path.toFile()); } },
        STATIC_STREAM { @Override Email read(Path path, byte[] bytes) { return EmailConverter.outlookMsgToEmail(new ByteArrayInputStream(bytes)); } },
        STATIC_METADATA_FILE { @Override Email read(Path path, byte[] bytes) { return EmailConverter.outlookMsgToEmailBuilderWithOutlookData(path.toFile()).buildEmail(); } },
        STATIC_METADATA_STREAM { @Override Email read(Path path, byte[] bytes) { return EmailConverter.outlookMsgToEmailBuilderWithOutlookData(new ByteArrayInputStream(bytes)).buildEmail(); } };
        abstract Email read(Path path, byte[] bytes);
    }
}
