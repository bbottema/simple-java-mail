package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.ReplyOptions;
import org.simplejavamail.api.email.ForwardOptions;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.config.ConfigLoader;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Stream;

import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.ADDRESS;
import static org.simplejavamail.mailer.internal.EmailContractTestSupport.NAME;
import static testutil.configcontracts.ConfigurationContractCoverage.invoke;
import static testutil.configcontracts.ConfigurationContractCoverage.record;

class EmailBootstrapRouteContractTest {
    static final List<Class<?>> EXTRA_SETUP_CONTRACTS = List.of(EmailStartingBuilder.class, ExactEmailBuilder.class, ConfiguredEmailConverter.class);
    static final byte[] EML = ("From: sender@example.org\r\nTo: reader@example.org\r\nSubject: Source\r\nMessage-ID: <source@example.org>\r\n"
            + "Date: Thu, 01 Jan 1970 00:00:01 +0000\r\nMIME-Version: 1.0\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\nBody\r\n")
            .getBytes(StandardCharsets.UTF_8);

    static Stream<Method> extraRoutes() {
        return EXTRA_SETUP_CONTRACTS.stream().flatMap(contract -> Arrays.stream(contract.getDeclaredMethods()))
                .filter(method -> method.getReturnType() == EmailPopulatingBuilder.class || method.getReturnType() == ExactEmailBuilder.class
                        || method.getReturnType().getEnclosingClass() == ConfiguredEmailConverter.class)
                .filter(method -> !hasDedicatedInputWitness(method))
                .sorted(java.util.Comparator.comparing(testutil.configcontracts.ConfigurationContractCoverage::signature));
    }

    // Existing behavior tests invoke these exact public signatures and publish their successful API evidence.
    // Keep byte-array capture and native Outlook file/path/string ownership boundaries in this matrix.
    private static boolean hasDedicatedInputWitness(final Method method) {
        if (method.getDeclaringClass() != ConfiguredEmailConverter.class || method.getParameterCount() != 1) { return false; }
        final Class<?> input = method.getParameterTypes()[0];
        switch (method.getName()) {
            case "fromEml": return input == String.class || input == InputStream.class || input == Path.class || input == java.io.File.class;
            case "fromMimeMessage": return input == MimeMessage.class;
            case "fromEmail": return input == Email.class;
            case "fromOutlookMsg": return input == InputStream.class;
            default: return false;
        }
    }

    static Stream<Method> templateRoutes() {
        return EmailContractTestSupport.routes(Set.of(ConfigurationAdoptionCatalogue.Owner.MAILER_TEMPLATE_SELECTION), MailerGenericBuilder.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("extraRoutes")
    void everyBootstrapAdapterPreservesItsInputContract(final Method method, @TempDir final Path directory) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        if (method.getDeclaringClass() == EmailStartingBuilder.class) { starting(method, mail, directory); }
        else if (method.getDeclaringClass() == ExactEmailBuilder.class) { exact(method, mail); }
        else { converterInput(method, mail, directory); }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("templateRoutes")
    void mailerTemplateSelectionHasAnObservedCompletionResult(final Method method) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        final MailerRegularBuilderImpl builder = new MailerRegularBuilderImpl(ConfigLoader.builder()
                .withMap(java.util.Map.of("simplejavamail.defaults.subject", "configured")).load()).withTransportModeLoggingOnly(true);
        final String name = method.getName();
        final boolean override = name.contains("Overrides");
        final Email old = mail.emailBuilder().startingBlank().withSubject("old").buildEmail();
        if (override) { builder.withEmailOverrides(old); } else { builder.withEmailDefaults(old); }
        final Email chosen = mail.emailBuilder().startingBlank().withSubject("chosen").buildEmail();
        assertThat(invoke(builder, method, method.getParameterCount() == 0 ? new Object[0] : new Object[] {chosen})).isSameAs(builder);
        final String expected = name.startsWith("withEmail") ? "chosen" : name.equals("withoutEmailDefaults") ? null : "configured";
        try (Mailer mailer = builder.buildMailer()) {
            assertThat(mailer.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(mail.emailBuilder().startingBlank().buildEmail()).getSubject())
                    .isEqualTo(expected);
        }
        record("rule", "email.template-selection");
    }

    private static void starting(final Method method, final SimpleJavaMail mail, final Path directory) throws Exception {
        final String name = method.getName();
        final List<Class<?>> parameterTypes = Arrays.asList(method.getParameterTypes());
        final EmailPopulatingBuilder sourceBuilder = mail.emailBuilder().startingBlank().from("sender@example.org").to("reader@example.org")
                .withSubject("Source").withPlainText("Body").withHTMLText("<p>Body</p>").fixingMessageId("<source@example.org>").fixingSentDate(Instant.ofEpochSecond(1));
        final Properties properties = new Properties();
        properties.setProperty("mail.host", "localhost");
        final Session session = Session.getInstance(properties);
        final Email source = mail.converter().fromEml(mail.converter().fromEmail(sourceBuilder.buildEmail()).withSession(session).toEmlBytes()).toEmail();
        final MimeMessage mime = parameterTypes.contains(MimeMessage.class)
                ? mail.converter().fromEmail(source).withSession(session).toMimeMessage() : null;
        final EmailContractTestSupport.BorrowedInput stream = parameterTypes.contains(InputStream.class)
                ? new EmailContractTestSupport.BorrowedInput(EML) : null;
        final Path path = parameterTypes.contains(Path.class) ? Files.write(directory.resolve("source.eml"), EML) : null;
        final Object[] args = new Object[method.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            final Class<?> type = method.getParameterTypes()[i];
            args[i] = type == Email.class ? source : type == EmailPopulatingBuilder.class ? sourceBuilder : type == MimeMessage.class ? mime
                    : type == byte[].class ? EML.clone() : type == InputStream.class ? stream : type == Path.class ? path
                    : type == boolean.class ? true : type == ReplyOptions.class
                    ? ReplyOptions.builder().withQuotingTemplate("<section>%s</section>").withUnencryptedContentAllowed(true).build()
                    : type == ForwardOptions.class ? ForwardOptions.allowUnencryptedContent() : "<section>%s</section>";
        }
        final Object selected = invoke(mail.emailBuilder(), method, args);
        if (selected instanceof ExactEmailBuilder) {
            if (method.getParameterTypes()[0] == byte[].class) { Arrays.fill((byte[]) args[0], (byte) 'X'); }
            final Email result = ((ExactEmailBuilder) selected).withEnvelopeRecipients(ADDRESS).buildEmail();
            assertThat(mail.converter().fromEmail(result).toEmlBytes()).containsExactly(EML);
            if (stream != null) {
                assertThat(stream.closed).isFalse();
            }
            record("rule", "email.exact-boundary");
        } else {
            final Email result = ((EmailPopulatingBuilder) selected).buildEmail();
            if (name.equals("startingBlank")) { assertThat(result.getSubject()).isNull(); assertThat(result.getRecipients()).isEmpty(); }
            else if (name.equals("copying")) { assertThat(result.getSubject()).isEqualTo("Source"); assertThat(result.getPlainText()).contains("Body"); }
            else if (name.equals("forwardingOriginal")) {
                assertThat(result.getSubject()).contains("Source");
                assertThat(result.getAttachments()).hasSize(1);
                assertThat(result.getAttachments().get(0).readAllBytes()).containsExactly(source.getInspection().getOriginalMessage().readAllBytes());
                record("rule", "email.original-forwarding");
            } else if (name.equals("forwarding")) {
                assertThat(result.getSubject()).contains("Source"); assertThat(result.getEmailToForward()).isNotNull();
                assertThat(result.getEmailToForward().getSubject()).isEqualTo("Source");
                if (method.getParameterTypes()[0] == MimeMessage.class) { assertThat(result.getEmailToForward()).isSameAs(mime); }
                record("field", "email.MAIL_TO_FORWARD");
            } else {
                assertThat(result.getSubject()).contains("Source").isNotEqualTo("Source");
                assertThat(result.getPlainText()).contains("Body");
                assertThat(result.getRecipients()).extracting(Recipient::getAddress).contains("sender@example.org");
                if (parameterTypes.contains(String.class) || parameterTypes.contains(ReplyOptions.class)) {
                    assertThat(result.getHTMLText()).contains("<section>", "Body");
                }
            }
            assertThat(source.getSubject()).isEqualTo("Source");
            record("rule", "email.starting-choices");
        }
    }

    private static void exact(final Method method, final SimpleJavaMail mail) {
        final ExactEmailBuilder builder = mail.emailBuilder().startingFromExactEml(EML).withEnvelopeRecipients("old@example.org")
                .withEnvelopeSender("old@example.org").withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withTlsRequiredForOnwardDelivery().build());
        final String name = method.getName();
        assertThat(invoke(builder, method, exactArguments(method))).isSameAs(builder);
        if (name.equals("withDeliveryEnvelope")) {
            assertThat(builder.getDeliveryEnvelope()).isEqualTo(storedEnvelope());
        } else if (name.equals("clearDeliveryEnvelope")) {
            assertThat(builder.getDeliveryEnvelope()).isNull();
            assertThat(builder.getEnvelopeSender()).isNull();
            assertThat(builder.getEnvelopeRecipients()).isEmpty();
            assertThat(builder.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()).isFalse();
            builder.withEnvelopeRecipients(ADDRESS);
        } else if (name.contains("EnvelopeRecipients")) {
            assertThat(builder.getEnvelopeRecipients()).extracting(Recipient::getAddress).containsExactlyElementsOf(name.startsWith("clear")
                    ? List.of() : List.of("old@example.org", ADDRESS));
            if (name.startsWith("clear")) { builder.withEnvelopeRecipients(ADDRESS); }
            record("field", "email.envelopeRecipients");
        } else if (name.contains("EnvelopeSender")) {
            assertThat(builder.getEnvelopeSender() == null ? null : builder.getEnvelopeSender().getAddress()).isEqualTo(name.startsWith("clear") ? null : ADDRESS);
            record("field", "email.envelopeSender");
        } else {
            assertThat(builder.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()).isFalse();
            assertThat(builder.getSmtpDeliveryOptions().getSendingToAcceptedRecipients()).isEqualTo(name.startsWith("useConfigured") ? null : true);
        }
        assertThat(mail.converter().fromEmail(builder.buildEmail()).toEmlBytes()).containsExactly(EML);
        record("rule", "email.exact-boundary");
    }

    private static Object[] exactArguments(final Method method) {
        if (method.getParameterCount() == 0) { return new Object[0]; }
        final Class<?> parameter = method.getParameterTypes()[0];
        if (parameter == SmtpDeliveryEnvelope.class) { return new Object[] {storedEnvelope()}; }
        if (parameter == String.class) { return new Object[] {ADDRESS}; }
        if (parameter == SmtpDeliveryOptions.class) {
            return new Object[] {SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build()};
        }
        if (parameter == Recipient[].class) { return new Object[] {new Recipient[] {new Recipient(NAME, ADDRESS, TO, null)}}; }
        if (parameter == String[].class) { return new Object[] {new String[] {ADDRESS}}; }
        return new Object[] {List.of(ADDRESS)};
    }

    private static SmtpDeliveryEnvelope storedEnvelope() {
        return SmtpDeliveryEnvelope.builder()
                .withSender("return@example.org")
                .withRecipients(List.of(new Recipient(NAME, ADDRESS, TO, null)))
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().fixingEnvelopeId("stored-id").build())
                .withDeliveryStatusNotificationRequired(true)
                .build();
    }

    @Test
    void storedDeliveryInstructionsAreReconstructedAndClearedIndependently() throws NoSuchMethodException {
        final SmtpDeliveryEnvelope expected = storedEnvelope();
        final Class<SmtpDeliveryEnvelope.Builder> contract = SmtpDeliveryEnvelope.Builder.class;
        final SmtpDeliveryEnvelope.Builder builder = SmtpDeliveryEnvelope.builder();
        invoke(builder, contract.getMethod("withSender", String.class), expected.getSender());
        invoke(builder, contract.getMethod("withRecipients", List.class), expected.getRecipients());
        invoke(builder, contract.getMethod("withSmtpDeliveryOptions", SmtpDeliveryOptions.class), expected.getSmtpDeliveryOptions());
        invoke(builder, contract.getMethod("withDeliveryStatusNotificationRequired", boolean.class), true);
        final SmtpDeliveryEnvelope snapshot = builder.build();
        assertThat(snapshot).isEqualTo(expected);

        final SmtpDeliveryEnvelope.Builder copy = contract.cast(invoke(snapshot, SmtpDeliveryEnvelope.class.getMethod("toBuilder")));
        assertThat(copy.build()).isEqualTo(snapshot);
        invoke(copy, contract.getMethod("clearDeliveryStatusNotificationRequired"));
        invoke(copy, contract.getMethod("clearSmtpDeliveryOptions"));
        invoke(copy, contract.getMethod("clearRecipients"));
        invoke(copy, contract.getMethod("clearSender"));
        assertThat(copy.build()).isEqualTo(SmtpDeliveryEnvelope.builder().build());
        assertThat(snapshot).isEqualTo(expected);
    }

    private static void converterInput(final Method method, final SimpleJavaMail mail, final Path directory) throws Exception {
        final String name = method.getName();
        final boolean outlook = name.equals("fromOutlookMsg");
        final byte[] bytes = outlook ? EmailContractTestSupport.resourceBytes("/test-messages/simple email with TO and CC.msg") : EML.clone();
        final Class<?> parameter = method.getParameterTypes()[0];
        final boolean fileInput = parameter == Path.class || parameter == java.io.File.class || outlook && parameter == String.class;
        final Path path = fileInput ? Files.write(directory.resolve(outlook ? "source.msg" : "source.eml"), bytes) : null;
        final EmailContractTestSupport.BorrowedInput stream = parameter == InputStream.class
                ? new EmailContractTestSupport.BorrowedInput(bytes) : null;
        final MimeMessage mime = parameter == MimeMessage.class
                ? new MimeMessage(Session.getInstance(new Properties()), new java.io.ByteArrayInputStream(EML)) : null;
        final Object source = parameter == Email.class ? mail.emailBuilder().startingBlank().from("sender@example.org")
                .to("reader@example.org").withSubject("Source").withPlainText("Body").buildEmail()
                : parameter == MimeMessage.class ? mime : parameter == InputStream.class ? stream
                : parameter == Path.class ? path : parameter == java.io.File.class ? path.toFile()
                : parameter == byte[].class ? bytes : outlook ? path.toString() : new String(bytes, StandardCharsets.UTF_8);
        final Object selected = invoke(mail.converter(), method, source);
        if (stream != null) {
            assertThat(stream.available()).isEqualTo(bytes.length);
        }
        if (parameter == byte[].class) { Arrays.fill(bytes, (byte) 'X'); }
        final String subject;
        if (selected instanceof ConfiguredEmailConverter.EmailConversion) { subject = ((ConfiguredEmailConverter.EmailConversion) selected).toMimeMessage().getSubject(); }
        else if (selected instanceof ConfiguredEmailConverter.OutlookConversion) { subject = ((ConfiguredEmailConverter.OutlookConversion) selected).toEmail().getSubject(); }
        else { subject = ((ConfiguredEmailConverter.IncomingConversion<?>) selected).toEmail().getSubject(); }
        assertThat(subject).isEqualTo(outlook ? "Test E-Mail" : "Source");
        if (stream != null) {
            assertThat(stream.closed).isFalse();
        }
        if (fileInput) { Files.delete(path); }
        record("rule", "converter.input-ownership");
    }
}
