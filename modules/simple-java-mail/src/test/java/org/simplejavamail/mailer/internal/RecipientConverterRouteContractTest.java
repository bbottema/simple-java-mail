package org.simplejavamail.mailer.internal;

import jakarta.mail.Message.RecipientType;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.IRecipientBuilder;
import org.simplejavamail.api.email.IRecipientsBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.email.config.OpenPgpReceiveConfig;
import org.simplejavamail.api.mailer.config.Pkcs12Config;
import org.simplejavamail.api.outlook.OutlookEmailConversionResult;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.converter.internal.ConfiguredEmailConverterImpl;
import org.simplejavamail.converter.internal.ConverterImportRouteProbe;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.ADDRESS;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.NAME;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.KEY_BYTES;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.captured;
import static testutil.configcontracts.ConfigurationContractCoverage.invoke;
import static testutil.configcontracts.ConfigurationContractCoverage.record;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecipientConverterRouteContractTest {
    private SimpleJavaMail mail;
    private Recipient recipient;
    private X509Certificate certificate;
    private Pkcs12Config store;

    @BeforeAll
    void prepareFixture() throws Exception {
        mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        recipient = new Recipient(NAME, ADDRESS, RecipientType.TO, null);
        certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(EmailContractTestSupport.resourceBytes("/pkcs12/smime_test_user.pem.standard.crt")));
        store = Pkcs12Config.builder()
                .pkcs12Store(EmailContractTestSupport.resourceBytes("/pkcs12/smime_keystore.pkcs12"))
                .storePassword("store-password").keyAlias("alias").keyPassword("key-password").build();
    }

    static Stream<Method> routes() {
        final Set<ConfigurationAdoptionCatalogue.Owner> legacyOwners = EnumSet.allOf(ConfigurationAdoptionCatalogue.Owner.class);
        legacyOwners.remove(ConfigurationAdoptionCatalogue.Owner.CONVERTER_IMPORT_LIMITS);
        legacyOwners.remove(ConfigurationAdoptionCatalogue.Owner.CONVERTER_CONTENT_PERMISSION);
        return EmailContractTestSupport.routes(legacyOwners, IRecipientBuilder.class, IRecipientsBuilder.class,
                ConfiguredEmailConverter.EmailConversion.class, ConfiguredEmailConverter.EmlConversion.class,
                ConfiguredEmailConverter.IncomingConversion.class, ConfiguredEmailConverter.OutlookConversion.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("routes")
    void eachRoutePreservesItsDeclaredValueAndOwnership(final Method method) throws Exception {
        if (method.getDeclaringClass() == IRecipientBuilder.class) { recipient(method); }
        else if (method.getDeclaringClass() == IRecipientsBuilder.class) { group(method); }
        else { converter(method); }
    }

    private void recipient(final Method method) throws Exception {
        final X509Certificate oldCertificate = mock(X509Certificate.class);
        final IRecipientBuilder builder = mail.recipientBuilder().withAddress("old@example.org").withName("old")
                .withType(RecipientType.TO).withSmimeCertificate(oldCertificate).withDeliveryStatusNotificationNotifyOptions(NotifyOption.FAILURE);
        final String name = method.getName();
        Object[] args = new Object[0];
        if (name.equals("withName")) { args = new Object[] {NAME}; }
        else if (name.equals("withType")) { args = new Object[] {RecipientType.CC}; }
        else if (name.equals("withSmimeCertificate")) { args = new Object[] {certificate}; }
        else if (name.equals("withDeliveryStatusNotificationNotifyOptions")) { args = new Object[] {new NotifyOption[] {NotifyOption.SUCCESS}}; }
        else if (name.startsWith("withAddress")) {
            final Object address = method.getParameterTypes()[0] == String.class ? "Embedded <" + ADDRESS + ">" : new InternetAddress(ADDRESS, "Embedded");
            args = method.getParameterCount() == 2 ? new Object[] {address, NAME} : new Object[] {address};
        }
        assertThat(invoke(builder, method, args)).isSameAs(builder);
        final Recipient result = builder.build();
        assertThat(result.getAddress()).isEqualTo(name.startsWith("withAddress") ? ADDRESS : "old@example.org");
        final String expectedName = name.equals("withName") || name.equals("withAddressAndFixedNameOrProvided") ? NAME
                : name.equals("withAddressAndNameOrDefault") ? "Embedded" : "old";
        assertThat(result.getName()).isEqualTo(expectedName);
        assertThat(result.getType()).isEqualTo(name.equals("withType") ? RecipientType.CC : RecipientType.TO);
        assertThat(result.getSmimeCertificate()).isSameAs(name.equals("clearingSmimeCertificate") ? null : name.equals("withSmimeCertificate") ? certificate : oldCertificate);
        assertThat(result.getDeliveryStatusNotificationNotifyOptions()).isEqualTo(name.equals("clearingDeliveryStatusNotificationNotifyOptions")
                ? Set.of() : name.equals("withDeliveryStatusNotificationNotifyOptions") ? Set.of(NotifyOption.SUCCESS) : Set.of(NotifyOption.FAILURE));
        recordRecipientFields();
    }

    private void group(final Method method) throws Exception {
        final String name = method.getName();
        if (name.contains("Smime") || name.contains("DeliveryStatusNotification")) { groupPolicy(method); return; }
        final IRecipientsBuilder builder = mail.recipientsBuilder().withFixedSmimeCertificate(certificate)
                .withFixedDeliveryStatusNotificationNotifyOptions(NotifyOption.SUCCESS);
        final List<Object> args = new ArrayList<>();
        final boolean rawCollection = name.contains("Addresses") || name.contains("Name") || method.getParameterCount() > 2;
        for (int i = 0; i < method.getParameterCount(); i++) {
            final Class<?> type = method.getParameterTypes()[i];
            if (type == String.class) { args.add(method.getParameterCount() == 2 ? "Embedded <" + ADDRESS + ">" : i == 0 ? NAME : "Embedded <" + ADDRESS + ">"); }
            else if (type == boolean.class) { args.add(true); }
            else if (type == RecipientType.class) { args.add(RecipientType.CC); }
            else if (type == Recipient.class) { args.add(recipient); }
            else if (type == Recipient[].class) { args.add(new Recipient[] {recipient}); }
            else if (type == String[].class) { args.add(new String[] {"Embedded <" + ADDRESS + ">"}); }
            else if (Collection.class.isAssignableFrom(type)) { args.add(name.contains("FromAddresses") ? List.of(new InternetAddress(ADDRESS, "Embedded"))
                    : rawCollection ? List.of("Embedded <" + ADDRESS + ">") : List.of(recipient)); }
            else { throw new AssertionError("No group argument for " + type); }
        }
        assertThat(invoke(builder, method, args.toArray())).isSameAs(builder);
        final Collection<Recipient> result = builder.buildRecipients();
        assertThat(result).hasSize(1);
        final Recipient selected = result.iterator().next();
        assertThat(selected.getAddress()).isEqualTo(ADDRESS);
        final boolean onlyRawAddress = name.equals("withRecipient") && method.getParameterCount() == 2;
        assertThat(selected.getName()).isEqualTo(name.contains("DefaultName") || onlyRawAddress ? "Embedded" : NAME);
        assertThat(selected.getType()).isEqualTo(java.util.Arrays.asList(method.getParameterTypes()).contains(RecipientType.class) ? RecipientType.CC : RecipientType.TO);
        assertThat(selected.getSmimeCertificate()).isSameAs(certificate);
        assertThat(selected.getDeliveryStatusNotificationNotifyOptions()).containsExactly(NotifyOption.SUCCESS);
        recordRecipientFields();
    }

    private void groupPolicy(final Method method) {
        final X509Certificate originalCertificate = mock(X509Certificate.class);
        final Recipient supplied = new Recipient("old", "old@example.org", RecipientType.TO, originalCertificate, List.of(NotifyOption.FAILURE));
        final Recipient missing = new Recipient("missing", "missing@example.org", RecipientType.TO, null);
        final IRecipientsBuilder builder = mail.recipientsBuilder().withRecipients(supplied, missing);
        final String name = method.getName();
        if (name.startsWith("reset")) {
            if (name.contains("Smime")) { builder.clearingSmimeCertificates(); }
            else { builder.clearingDeliveryStatusNotificationNotifyOptions(); }
        }
        final Object[] args = method.getParameterCount() == 0 ? new Object[0] : new Object[] {name.contains("Smime")
                ? certificate : new NotifyOption[] {NotifyOption.SUCCESS}};
        assertThat(invoke(builder, method, args)).isSameAs(builder);
        final List<Recipient> result = new ArrayList<>(builder.buildRecipients());
        assertThat(result).hasSize(2);
        if (name.contains("Smime")) {
            assertThat(result.get(0).getSmimeCertificate()).isSameAs(name.startsWith("clearing") ? null
                    : name.contains("Fixed") ? certificate : originalCertificate);
            assertThat(result.get(1).getSmimeCertificate()).isSameAs(name.startsWith("reset") || name.startsWith("clearing") ? null : certificate);
            assertThat(result.get(0).getDeliveryStatusNotificationNotifyOptions()).containsExactly(NotifyOption.FAILURE);
        } else {
            assertThat(result.get(0).getDeliveryStatusNotificationNotifyOptions()).isEqualTo(name.startsWith("clearing") ? Set.of()
                    : name.contains("Fixed") ? Set.of(NotifyOption.SUCCESS) : Set.of(NotifyOption.FAILURE));
            assertThat(result.get(1).getDeliveryStatusNotificationNotifyOptions()).isEqualTo(name.startsWith("reset") || name.startsWith("clearing") ? Set.of() : Set.of(NotifyOption.SUCCESS));
            assertThat(result.get(0).getSmimeCertificate()).isSameAs(originalCertificate);
        }
        assertThat(supplied.getSmimeCertificate()).isSameAs(originalCertificate);
        assertThat(supplied.getDeliveryStatusNotificationNotifyOptions()).containsExactly(NotifyOption.FAILURE);
        record("field", "recipient.certificate"); record("field", "recipient.notify"); record("rule", "recipient.policy");
    }

    private static void recordRecipientFields() {
        for (String field : List.of("name", "address", "type", "certificate", "notify")) { record("field", "recipient." + field); }
    }

    private void converter(final Method method) throws Exception {
        final String name = method.getName();
        final boolean outlook = method.getDeclaringClass() == ConfiguredEmailConverter.OutlookConversion.class;
        final byte[] bytes = outlook ? EmailContractTestSupport.resourceBytes("/test-messages/simple email with TO and CC.msg") : EmailBootstrapRouteContractTest.EML;
        final EmailContractTestSupport.BorrowedInput input = new EmailContractTestSupport.BorrowedInput(bytes);
        final ConfiguredEmailConverterImpl converter = spy((ConfiguredEmailConverterImpl) mail.converter());
        if (method.getDeclaringClass() == ConfiguredEmailConverter.IncomingConversion.class) {
            ConverterImportRouteProbe.stubMimeImport(converter, mail.emailBuilder().startingBlank().withSubject("Imported"));
        }
        if (outlook && name.contains("Smime")) {
            final OutlookEmailConversionResult imported = mock(OutlookEmailConversionResult.class);
            doReturn(mail.emailBuilder().startingBlank().withSubject("Imported")).when(imported).getEmailBuilder();
            ConverterImportRouteProbe.stubOutlookImport(converter, imported, bytes);
        }
        final Object receiver;
        if (method.getDeclaringClass() == ConfiguredEmailConverter.EmailConversion.class) {
            receiver = converter.fromEmail(mail.emailBuilder().startingBlank().from("sender@example.org").to("reader@example.org")
                    .withSubject("Source").withPlainText("Body").fixingMessageId("<converter-route@example.org>").buildEmail());
        } else if (outlook) { receiver = converter.fromOutlookMsg(input); }
        else { receiver = converter.fromEml(input); }
        final boolean usesSession = name.contains("Session")
                || method.getDeclaringClass() == ConfiguredEmailConverter.IncomingConversion.class;
        final Session session = usesSession ? Session.getInstance(new Properties()) : null;
        if (method.getDeclaringClass() == ConfiguredEmailConverter.IncomingConversion.class) {
            ((ConfiguredEmailConverter.EmlConversion) receiver).withSession(session);
        }
        final String field;
        final Object selected;
        if (name.contains("Session")) { field = "session"; selected = session; }
        else if (name.contains("Governance")) {
            field = "governance";
            selected = new MailerRegularBuilderImpl(ConfigLoader.builder().load())
                    .withEmailOverrides(mail.emailBuilder().startingBlank().withSubject("Governed").buildEmail()).buildEmailGovernance();
        }
        else if (name.contains("Smime")) { field = "pkcs12Config"; selected = store; }
        else if (name.contains("OpenPgp")) {
            field = "openPgpReceiveConfig";
            selected = OpenPgpReceiveConfig.builder().addVerificationKeyRing(KEY_BYTES).build();
        }
        else if (name.contains("FetchAttachmentData")) { field = "fetchAttachmentData"; selected = false; }
        else { throw new AssertionError("No legacy converter option fixture for " + method); }
        if (name.startsWith("clear") || name.startsWith("reset")) {
            final Method seed = java.util.Arrays.stream(method.getDeclaringClass().getMethods()).filter(candidate -> candidate.getName().equals(
                    field.equals("session") ? "withSession" : field.equals("governance") ? "withEmailGovernance" : field.equals("pkcs12Config")
                            ? "withSmimeDecryption" : field.equals("openPgpReceiveConfig") ? "withOpenPgpReceiveConfig" : "withFetchAttachmentData")).findFirst().orElseThrow();
            seed.invoke(receiver, selected);
        }
        assertThat(invoke(receiver, method, method.getParameterCount() == 0 ? new Object[0] : new Object[] {selected})).isSameAs(receiver);
        final Object expected = name.startsWith("clear") || name.startsWith("reset") ? field.equals("fetchAttachmentData")
                ? org.simplejavamail.api.email.EmailStartingBuilder.DEFAULT_FETCH_ATTACHMENT_DATA : null : selected;
        assertThat(captured(receiver, field)).isSameAs(expected);
        if (field.equals("fetchAttachmentData")) { assertThat(captured(receiver, "attachmentDataConfigured")).isEqualTo(!name.startsWith("reset")); }
        assertThat(input.available()).isEqualTo(bytes.length);
        assertThat(input.closed).isFalse();
        if (field.equals("session") || field.equals("governance")) {
            final MimeMessage rendered = receiver instanceof ConfiguredEmailConverter.EmailConversion
                    ? ((ConfiguredEmailConverter.EmailConversion) receiver).toMimeMessage()
                    : receiver instanceof ConfiguredEmailConverter.OutlookConversion ? ((ConfiguredEmailConverter.OutlookConversion) receiver).toMimeMessage()
                    : ((ConfiguredEmailConverter.EmlConversion) receiver).toMimeMessage();
            if (field.equals("session")) {
                if (expected == null) { assertThat(rendered.getSession()).isNotSameAs(session); }
                else { assertThat(rendered.getSession()).isSameAs(session); }
            } else { assertThat(rendered.getSubject()).isEqualTo(expected == null ? outlook ? "Test E-Mail" : "Source" : "Governed"); }
        } else if (outlook) {
            assertThat(((ConfiguredEmailConverter.OutlookConversion) receiver).toEmailBuilder().getSubject()).isEqualTo("Imported");
            ConverterImportRouteProbe.verifyOutlookImport(converter, expected == null ? null : store);
            assertThat(input.available()).isZero();
        } else {
            assertThat(((ConfiguredEmailConverter.IncomingConversion<?>) receiver).toEmailBuilder().getSubject()).isEqualTo("Imported");
            ConverterImportRouteProbe.verifyMimeImport(converter, session,
                    field.equals("pkcs12Config") && expected != null ? store : null,
                    field.equals("openPgpReceiveConfig") ? (OpenPgpReceiveConfig) expected : null,
                    field.equals("fetchAttachmentData") ? (Boolean) expected : org.simplejavamail.api.email.EmailStartingBuilder.DEFAULT_FETCH_ATTACHMENT_DATA);
            assertThat(input.available()).isZero();
        }
        assertThat(input.closed).isFalse();
        record("field", "converter." + (field.equals("pkcs12Config") ? "smime" : field.equals("openPgpReceiveConfig") ? "openpgp"
                : field.equals("fetchAttachmentData") ? "fetchAttachments" : field));
        record("rule", "converter.options");
    }
}
