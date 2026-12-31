package org.simplejavamail.mailer.internal;

import jakarta.mail.util.ByteArrayDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.mailer.MailInvalidAddressException;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.TO;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.NEVER;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.SUCCESS;

/** The expected mailboxes are written independently of the parser, including each repeated occurrence. */
@Timeout(30)
class GroupDeliveryContractTest {
    private static final String BUYER = "buyer@example.org";
    private static final String ARCHIVE = "archive@example.org";
    private static final String VISIBLE = "visible@example.org";
    private static final String TEAM = "Accounts: buyer@example.org, archive@example.org;";
    private static final byte[] STORED = "From: sender@example.org\r\nTo: visible@example.org\r\nSubject: Invoice\r\n\r\nBill\r\n".getBytes(US_ASCII);
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

    enum Source { LIST, HEADER, OVERRIDE, SAVED }

    static Stream<Arguments> deliveryInputs() {
        return Stream.of(Source.values()).flatMap(source -> Stream.of(TEAM, TEAM + " ", TEAM + "\t",
                TEAM + " (Finance)", "Accounts: \"Buyer, Pat\" <buyer@example.org>, archive@example.org; (Finance) ")
                .map(group -> Arguments.of(source, group)));
    }

    @ParameterizedTest
    @MethodSource("deliveryInputs")
    void previewDoesNotOpenContent(final Source source, final String group) throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final Email invoice = invoice(source, group, reads);
        try (Mailer mailer = offline()) {
            assertThat(mailer.previewDeliveryEnvelope(invoice).getRecipients()).containsExactlyElementsOf(expected(source));
            assertThat(mailer.previewDeliveryRoutes(invoice).getCommonDeliveryEnvelope().orElseThrow().getRecipients())
                    .containsExactlyElementsOf(expected(source));
            assertThat(reads).hasValue(0);
        }
    }

    @ParameterizedTest
    @MethodSource("deliveryInputs")
    void bothRehearsalsAndTheRestoredJobKeepEachChoice(final Source source, final String group) throws Exception {
        final Email invoice = invoice(source, group, new AtomicInteger());
        try (Mailer mailer = offline()) {
            final var base = mailer.rehearse(invoice, false);
            final var full = mailer.rehearse(invoice);
            for (var rehearsal : List.of(base, full)) {
                assertThat(rehearsal.getEnvelopeRecipients()).containsExactly(BUYER, ARCHIVE, BUYER);
                assertThat(rehearsal.getDeliveryEnvelope().getRecipients()).containsExactlyElementsOf(expected(source));
            }
            if (source == Source.HEADER) {
                assertThat(full.getEffectiveEmail().getToRecipients().get(0).getAddress()).isEqualTo(group);
                assertThat(new String(full.getEmlBytes(), US_ASCII)).contains("Accounts:", BUYER, ARCHIVE);
            } else if (source == Source.OVERRIDE) {
                assertThat(full.getEffectiveEmail().getOverrideReceivers().get(0).getAddress()).isEqualTo(group);
                assertThat(new String(full.getEmlBytes(), US_ASCII)).contains("To: " + VISIBLE).doesNotContain(ARCHIVE);
            } else if (source == Source.SAVED) {
                assertThat(full.getEmlBytes()).isEqualTo(STORED);
            }
            final Email queued = mail.integration().finalizeForQueue(full);
            final byte[] bytes = mail.converter().fromEmail(queued).toEmlBytes();
            assertThat(bytes).isEqualTo(full.getEmlBytes());
            final var saved = queued.getDeliveryEnvelope();
            assertThat(saved.getRecipients()).containsExactlyElementsOf(expected(source));
            final Email restored = mail.integration().preparerForExactEml((byte[] content) -> content, ignored -> saved).prepare(bytes);
            assertThat(mailer.previewDeliveryEnvelope(restored)).isEqualTo(saved);
            assertThat(mail.converter().fromEmail(restored).toEmlBytes()).isEqualTo(bytes);
        }
    }

    @ParameterizedTest
    @MethodSource("deliveryInputs")
    void allowanceCountsEachMailboxBeforeReadingContent(final Source source, final String group) throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final Email invoice = invoice(source, group, reads);
        try (RecordingSmtpServer relay = relay();
             Mailer mailer = sender(mail, relay).withSendingLimitsConfig(SendingLimitsConfig.builder()
                     .withRecipientRateLimit(2, Duration.ofMinutes(1)).build()).buildMailer()) {
            assertThatThrownBy(() -> mailer.sync().sendMail(invoice)).hasMessageContaining("3 envelope recipients").hasMessageContaining("only 2");
            assertThat(relay.commands()).isEmpty();
            assertThat(reads).hasValue(0);
        }
    }

    @ParameterizedTest
    @MethodSource("deliveryInputs")
    void probeAndSendReachTheSameMailboxes(final Source source, final String group) throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final Email invoice = invoice(source, group, reads);
        try (RecordingSmtpServer relay = relay(); Mailer mailer = sender(mail, relay).buildMailer()) {
            final var report = mailer.sync().probe().recipients(invoice);
            assertThat(reads).hasValue(0);
            assertThat(relay.messages()).isEmpty();
            assertCommands(relay, 0, expected(source));
            assertThat(report.isSuccessful()).as(report.getFailureDescription()).isTrue();
            assertThat(report.getRecipientResults()).extracting(result -> result.getEnvelopeAddress()).containsExactly(BUYER, ARCHIVE, BUYER);
            assertSubmission(mailer, relay, invoice, expected(source));
            if (source == Source.SAVED) {
                assertThat(relay.messages().get(0)).isEqualTo(STORED);
            } else {
                assertThat(reads.get()).isPositive();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("deliveryInputs")
    void submissionIsCheckedIndependentlyOfProbeAndPreview(final Source source, final String group) throws Exception {
        final Email invoice = invoice(source, group, new AtomicInteger());
        try (RecordingSmtpServer relay = relay(); Mailer mailer = sender(mail, relay).buildMailer()) {
            assertSubmission(mailer, relay, invoice, expected(source));
            final Email queued = mail.integration().finalizeForQueue(mailer.rehearse(invoice));
            assertSubmission(mailer, relay, queued, expected(source));
            assertThat(relay.messages().get(1)).isEqualTo(mail.converter().fromEmail(queued).toEmlBytes());
        }
    }

    private Email invoice(final Source source, final String group, final AtomicInteger reads) {
        final Recipient team = new Recipient(null, group, TO, null, List.of(FAILURE));
        final Recipient duplicate = new Recipient(null, BUYER, TO, null, List.of(NEVER));
        if (source == Source.SAVED) {
            final var envelope = SmtpDeliveryEnvelope.builder().withRecipients(List.of(team, duplicate)).build();
            return mail.emailBuilder().startingFromExactEml(STORED).withDeliveryEnvelope(envelope).buildEmail();
        }
        final var draft = mail.emailBuilder().startingBlank().from("sender@example.org").withPlainText("Bill")
                .withAttachment("invoice.txt", new ByteArrayDataSource(new byte[0], "text/plain") {
                    @Override public InputStream getInputStream() {
                        reads.incrementAndGet();
                        return new ByteArrayInputStream("Invoice".getBytes(US_ASCII));
                    }
                });
        switch (source) {
            case LIST: return draft.to(group).withRecipients(duplicate).buildEmail();
            case HEADER: return draft.withRecipients(team, duplicate).buildEmail();
            case OVERRIDE: return draft.to(VISIBLE).withOverrideReceivers(team, duplicate).buildEmail();
            default: throw new AssertionError(source);
        }
    }

    private static List<Recipient> expected(final Source source) {
        return source == Source.LIST ? List.of(mailbox(BUYER), mailbox(ARCHIVE), mailbox(BUYER, NEVER))
                : List.of(mailbox(BUYER, FAILURE), mailbox(ARCHIVE, FAILURE), mailbox(BUYER, NEVER));
    }

    static Stream<Arguments> privateCopies() {
        return Stream.of("", " ", "\t", " (Finance)", " (a) (b) ")
                .flatMap(suffix -> Stream.of(Arguments.of(suffix, true), Arguments.of(suffix, false)));
    }

    @ParameterizedTest
    @MethodSource("privateCopies")
    void aRequiredArchiveInTheMiddleOfAPrivateGroupKeepsItsOwnPositionAndPreference(
            final String suffix, final boolean includeDefaults) throws Exception {
        final Recipient copies = new Recipient(null, "Copies: first@example.org, archive@example.org, last@example.org;" + suffix,
                BCC, null, List.of(FAILURE));
        final var draft = mail.emailBuilder().startingBlank().from("orders@example.org").to(BUYER)
                .withRecipients(copies).withPlainText("Invoice");
        if (!includeDefaults) {
            draft.withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().build());
        }
        final Email invoice = draft.buildEmail();
        // The group satisfies the lock. A selected default with a different NOTIFY preference is a distinct value (ADR 0037).
        final List<Recipient> recipients = includeDefaults
                ? List.of(mailbox(BUYER), mailbox("first@example.org", FAILURE), mailbox(ARCHIVE, FAILURE),
                        mailbox("last@example.org", FAILURE), mailbox(ARCHIVE))
                : List.of(mailbox(BUYER), mailbox("first@example.org", FAILURE), mailbox(ARCHIVE, FAILURE),
                        mailbox("last@example.org", FAILURE));
        try (RecordingSmtpServer relay = relay(); Mailer mailer = sender(locked(), relay).buildMailer()) {
            final var rehearsal = mailer.rehearse(invoice);
            assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).doesNotContain(ARCHIVE);
            assertThat(rehearsal.getDeliveryEnvelope().getRecipients()).containsExactlyElementsOf(recipients);
            assertThat(mailer.previewDeliveryEnvelope(invoice).getRecipients()).containsExactlyElementsOf(recipients);
            assertSubmission(mailer, relay, invoice, recipients);
            assertThat(new String(relay.messages().get(0), US_ASCII)).doesNotContain(ARCHIVE);
            assertThat(invoice.getBccRecipients()).containsExactly(copies);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "\u2002"})
    void aPrivateArchiveUsesTheSameMailboxWithOrWithoutSendingLimits(final String padding) throws Exception {
        final Recipient copy = new Recipient(null, padding + "archive@EXAMPLE.ORG" + padding, BCC, null);
        final Email invoice = mail.emailBuilder().startingBlank().from("orders@example.org").to(BUYER)
                .withRecipients(copy).withPlainText("Invoice").buildEmail();
        final List<Recipient> expected = List.of(mailbox(BUYER), mailbox("archive@EXAMPLE.ORG"));
        try (var relay = relay(); var unlimited = sender(locked(), relay).buildMailer();
             var limited = sender(locked(), relay).withSendingLimitsConfig(SendingLimitsConfig.builder()
                     .withRecipientRateLimit(2, Duration.ofMinutes(1)).build()).buildMailer()) {
            final var rehearsal = unlimited.rehearse(invoice);
            assertThat(rehearsal.getDeliveryEnvelope().getRecipients()).containsExactlyElementsOf(expected);
            assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).doesNotContainIgnoringCase(ARCHIVE);
            assertSubmission(unlimited, relay, invoice, expected);
            assertThat(limited.previewDeliveryEnvelope(invoice)).isEqualTo(rehearsal.getDeliveryEnvelope());
            final int beforeProbe = relay.commands().size();
            assertThat(limited.sync().probe().recipients(invoice).isSuccessful()).isTrue();
            assertCommands(relay, beforeProbe, expected);
            assertSubmission(limited, relay, invoice, expected);
            assertThat(invoice.getBccRecipients()).containsExactly(copy);
        }
    }

    @Test
    void composedSenderUsesTheSameHeaderAsSubmissionButAnExplicitProbeSenderIsStrict() throws Exception {
        final String padded = "  orders@example.org  ";
        final var invoice = mail.emailBuilder().startingBlank().from(new Recipient(null, padded, null, null))
                .to(BUYER).withPlainText("Invoice").buildEmail();
        try (var relay = relay(); var mailer = sender(mail, relay).buildMailer()) {
            assertThat(mailer.sync().probe().withEnvelopeSender(padded).recipients(invoice).isSuccessful()).isFalse();
            assertThat(relay.commands()).noneMatch(command -> command.startsWith("MAIL FROM:"));
            final var report = mailer.sync().probe().recipients(invoice);
            assertSubmission(mailer, relay, invoice, List.of(mailbox(BUYER)));
            assertThat(report.isSuccessful()).as(report.getFailureDescription()).isTrue();
            assertThat(report.getEnvelopeSender()).isEqualTo("orders@example.org");
            // Only submission can generate an ENVID. Both commands must carry the same return mailbox.
            assertThat(relay.commands()).filteredOn(command -> command.startsWith("MAIL FROM:")).hasSize(2)
                    .allSatisfy(command -> assertThat(command).startsWith("MAIL FROM:<orders@example.org>"));
            assertThat(invoice.getFromRecipient().getAddress()).isEqualTo(padded);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t", " (Finance)"})
    void anOverrideContainingTheRequiredCopyNeedsNoExtraRcpt(final String suffix) throws Exception {
        final Email invoice = invoice(Source.OVERRIDE, TEAM + suffix, new AtomicInteger());
        try (RecordingSmtpServer relay = relay(); Mailer mailer = sender(locked(), relay).buildMailer()) {
            assertSubmission(mailer, relay, invoice, expected(Source.OVERRIDE));
            assertThat(mailer.previewDeliveryEnvelope(invoice).getRecipients()).containsExactlyElementsOf(expected(Source.OVERRIDE));
            assertThat(new String(relay.messages().get(0), US_ASCII)).contains("To: " + VISIBLE).doesNotContain(ARCHIVE);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"None:;", "None:; ", "None:; (empty)", "None: \t; (empty)"})
    void anEmptyGroupCannotRequireDsnFromTheRelay(final String empty) throws Exception {
        final Email invoice = mail.emailBuilder().startingBlank().from("orders@example.org").to(VISIBLE)
                .withOverrideReceivers(mailbox(empty, SUCCESS), mailbox(BUYER)).withPlainText("Invoice").buildEmail();
        try (RecordingSmtpServer relay = new RecordingSmtpServer(); Mailer mailer = sender(mail, relay).buildMailer()) {
            assertThat(mailer.sync().sendMail(invoice).getAcceptedRecipients()).containsExactly(BUYER);
            assertThat(relay.commands()).filteredOn(command -> command.startsWith("RCPT TO:"))
                    .containsExactly("RCPT TO:<" + BUYER + ">");
            assertThat(mailer.previewDeliveryEnvelope(invoice).getRecipients()).containsExactly(mailbox(BUYER));
            assertThat(mailer.rehearse(invoice).getDeliveryEnvelope().getRecipients()).containsExactly(mailbox(BUYER));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t", " (Finance)"})
    void anEmptyAndAnOccupiedGroupBetweenDuplicatesCannotShiftPreferences(final String suffix) throws Exception {
        final Email invoice = mail.emailBuilder().startingBlank().from("orders@example.org").to(VISIBLE)
                .withOverrideReceivers(mailbox(BUYER, SUCCESS), mailbox("Empty:;" + suffix, NEVER),
                        mailbox(TEAM + suffix, FAILURE), mailbox(BUYER, NEVER)).withPlainText("Invoice").buildEmail();
        final List<Recipient> recipients = List.of(mailbox(BUYER, SUCCESS), mailbox(BUYER, FAILURE),
                mailbox(ARCHIVE, FAILURE), mailbox(BUYER, NEVER));
        try (RecordingSmtpServer relay = relay(); Mailer mailer = sender(mail, relay).buildMailer()) {
            assertSubmission(mailer, relay, invoice, recipients);
            assertThat(mailer.previewDeliveryEnvelope(invoice).getRecipients()).containsExactlyElementsOf(recipients);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {":buyer@example.org;", " \t:buyer@example.org; (note)", "Outer:Inner:buyer@example.org;;",
            "Outer:Inner:buyer@example.org;; ", "Accounts:buyer@example.org", "Accounts:buyer@example.org; unexpected",
            "Accounts:buyer@example.org; (unfinished", "A:buyer@example.org;, B:archive@example.org;",
            "Accounts:buyer@example.org;;", "Accounts:buyer@example.org; ,", "Accounts:buyer@;",
            "Acct (comment): buyer@example.org, auditor@example.org",
            "Acct (comment): buyer@example.org, auditor@example.org (missing terminator;)",
            "Acct: <buyer@example.org> auditor@example.org;",
            "Acct: buyer@example.org (comment) auditor@example.org;",
            "solo@example.org Ops: one@example.org, two@example.org;"})
    void aSingleSavedEntryCannotHideAnAmbiguousOrMalformedGroup(final String group) {
        assertThatThrownBy(() -> SmtpDeliveryEnvelope.builder().withRecipients(List.of(mailbox(group))).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"<buyer@example.org> auditor", "buyer@example.org (sales) auditor", "<buyer@example.org> local (team)",
            "buyer@example.org (sales) auditor, local", "<buyer@example.org> local, buyer@example.org"})
    void aMissingCommaCannotSilentlyRemoveALocalGroupMember(final String members) {
        final String group = "Accounts: " + members + ";";
        assertThatThrownBy(() -> SmtpDeliveryEnvelope.builder().withRecipients(List.of(mailbox(group))).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(mail.emailBuilder().startingBlank().to(group).buildEmail().getToRecipients())
                .extracting(Recipient::getAddress).containsExactly(group);
    }

    @Test
    void aCommentAfterAnAngleAddressAndALocalMemberCanBothBeKept() {
        final String group = "Accounts: Buyer (sales) <buyer@example.org> (contact), local (team);";
        assertThat(SmtpDeliveryEnvelope.builder().withRecipients(List.of(mailbox(group, FAILURE))).build().getRecipients())
                .containsExactly(mailbox(BUYER, FAILURE), mailbox("local", FAILURE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"solo@example.org (comment): buyer@example.org, auditor@example.org",
            "solo@example.org (comment): local", "solo@example.org (comment) auditor", "<solo@example.org> auditor"})
    void aTruncatedGroupCannotBecomeASingleMailbox(final String source) {
        assertThatThrownBy(() -> mail.emailBuilder().startingFromExactEml(STORED).withEnvelopeRecipients(source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mail.emailBuilder().startingFromExactEml(STORED).withEnvelopeSender(source))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(mail.emailBuilder().startingBlank().from(source).getFromRecipient().getAddress()).isEqualTo(source);
        assertThat(mail.recipientBuilder().to(source).getAddress()).isEqualTo(source);
        assertThat(mail.emailBuilder().startingBlank().to(source).getRecipients())
                .extracting(Recipient::getAddress).containsExactly(source);
    }

    @Test
    void commentsInsideADisplayNameDoNotMarkTheEndOfAMailbox() {
        final String name = "Sales (West) Team <buyer@example.org> (contact)";
        assertThat(mail.emailBuilder().startingFromExactEml(STORED).withEnvelopeSender(name).getEnvelopeSender().getAddress())
                .isEqualTo(BUYER);
        assertThat(mail.emailBuilder().startingBlank().from(name).getFromRecipient().getAddress()).isEqualTo(BUYER);
    }

    @Test
    void aMailboxBeforeAGroupCannotDisappearFromOneTypedEntry() {
        final Recipient mixed = mailbox("solo@example.org, Ops: one@example.org, two@example.org;", NEVER);
        assertThatThrownBy(() -> SmtpDeliveryEnvelope.builder().withRecipients(List.of(mixed)).build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("group");
    }

    @Test
    void aCommaInTheNameCannotHideAnExtraAddressAfterTheGroup() {
        final String group = "\"East, West\": first@example.org, second@example.org";
        assertThatThrownBy(() -> SmtpDeliveryEnvelope.builder()
                .withRecipients(List.of(mailbox(group + ";, last@example.org", FAILURE))).build())
                .isInstanceOf(IllegalArgumentException.class);

        final var saved = SmtpDeliveryEnvelope.builder()
                .withRecipients(List.of(mailbox(group + ", last@example.org;", FAILURE))).build();
        final Email exact = mail.emailBuilder().startingFromExactEml(STORED).withDeliveryEnvelope(saved).buildEmail();
        assertThat(exact.getDeliveryEnvelope().getRecipients()).containsExactly(
                mailbox("first@example.org", FAILURE), mailbox("second@example.org", FAILURE), mailbox("last@example.org", FAILURE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"buyer@example.org (account: billing; urgent)", "buyer@[IPv6:2001:db8::1]",
            "\"accounts:billing;\"@example.org", "buyer@example.org (account (billing: urgent))"})
    void mailboxPunctuationOutsideGroupSyntaxKeepsTheOriginalEntry(final String address) {
        final Recipient choice = mailbox(address, NEVER);
        assertThat(SmtpDeliveryEnvelope.builder().withRecipients(List.of(choice)).build().getRecipients()).containsExactly(choice);
    }

    @Test
    void commentsQuotedNamesAndLooseLocalMembersDoNotCountAsMissingMailboxes() {
        final Recipient team = mailbox("Ops: \"Team @ HQ\" <buyer@example.org>, local, "
                + "\"desk@support\"@example.org (see: ops@example.org), auditor@[IPv6:2001:db8::1];", NEVER);
        assertThat(SmtpDeliveryEnvelope.builder().withRecipients(List.of(team)).build().getRecipients())
                .containsExactly(mailbox(BUYER, NEVER), mailbox("local", NEVER), mailbox("\"desk@support\"@example.org", NEVER),
                        mailbox("auditor@[IPv6:2001:db8::1]", NEVER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Ops: urgent\" ", "Ops (team:urgent)"})
    void aColonInsideAGroupNameKeepsEveryMailboxInAList(final String name) {
        final String group = name + ": buyer@example.org, auditor@example.org;";
        assertThat(mail.emailBuilder().startingBlank().to(group).buildEmail().getToRecipients())
                .extracting(Recipient::getAddress).containsExactly(BUYER, "auditor@example.org");
        assertThat(mail.recipientsBuilder().withRecipientsWithDefaultName("Default", TO, group).buildRecipients())
                .containsExactly(new Recipient("Default", BUYER, TO, null), new Recipient("Default", "auditor@example.org", TO, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"solo@example.org (comment): buyer@example.org, auditor@example.org",
            "Acct (comment): buyer@example.org, auditor@example.org"})
    void aTruncatedListParseKeepsTheWholeSourceForValidation(final String source) {
        assertThat(mail.emailBuilder().startingBlank().to(source).buildEmail().getToRecipients())
                .containsExactly(new Recipient(null, source, TO, null));
    }

    @Test
    void listCommentsAndQuotedNamesCanMentionAnotherAddress() {
        final String source = "buyer@example.org (formerly: primary@example.org), "
                + "\"Ops: urgent@desk\": auditor@example.org, \"desk@ops\"@example.org;";
        assertThat(mail.emailBuilder().startingBlank().to(source).buildEmail().getToRecipients())
                .extracting(Recipient::getAddress).containsExactly(BUYER, "auditor@example.org", "\"desk@ops\"@example.org");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Ops", "\"Ops: urgent\"", "Ops (team: urgent)", "\"solo@example.org Ops\"",
            "(Ops: solo@example.org, one@example.org, two@example.org;) Ops"})
    void oneNamedGroupKeepsItsEntireMembership(final String name) {
        final Recipient team = mailbox(name + ": solo@example.org, one@example.org, two@example.org;", NEVER);
        assertThat(SmtpDeliveryEnvelope.builder().withRecipients(List.of(team)).build().getRecipients())
                .containsExactly(mailbox("solo@example.org", NEVER), mailbox("one@example.org", NEVER), mailbox("two@example.org", NEVER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"hello:world;\"@example.org", "\"A, B\"@example.org", "\"Accounts:;\"@example.org"})
    void quotedPunctuationDoesNotIdentifyAGroup(final String address) throws Exception {
        final var choice = mailbox(address, FAILURE);
        final var envelope = SmtpDeliveryEnvelope.builder().withRecipients(List.of(choice)).build();
        assertThat(envelope.getRecipients()).containsExactly(choice);
        final Email exact = mail.emailBuilder().startingFromExactEml(STORED).withDeliveryEnvelope(envelope).buildEmail();
        try (Mailer mailer = offline()) {
            assertThat(mailer.previewDeliveryEnvelope(exact).getRecipients()).containsExactly(choice);
            assertThat(mailer.rehearse(exact).getEmlBytes()).isEqualTo(STORED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {TEAM, TEAM + " ", TEAM + " (Finance)"})
    void singularInputsStillRequireOneMailbox(final String group) {
        assertThatThrownBy(() -> mail.emailBuilder().startingBlank().from(group)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mail.emailBuilder().startingFromExactEml(STORED).withEnvelopeRecipients(group).buildEmail())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theConfiguredValidatorStillSeesTheOriginalTypedOverride() throws Exception {
        final Email invoice = invoice(Source.OVERRIDE, TEAM, new AtomicInteger());
        try (Mailer strict = mail.mailerBuilder().withProperty("mail.from", "sender@example.org").withTransportModeLoggingOnly(true)
                .withValidationConfig(ValidationConfig.builder().withEmailValidator(com.sanctionco.jmail.JMail.validator()).build())
                .buildMailer()) {
            assertThatThrownBy(() -> strict.rehearse(invoice)).isInstanceOf(MailInvalidAddressException.class);
            assertThat(invoice.getOverrideReceivers().get(0).getAddress()).isEqualTo(TEAM);
        }
    }

    private static void assertSubmission(final Mailer mailer, final RecordingSmtpServer relay, final Email invoice,
            final List<Recipient> recipients) throws Exception {
        final int start = relay.commands().size();
        final int before = relay.messages().size();
        final var receipt = mailer.sync().sendMail(invoice);
        assertCommands(relay, start, recipients);
        assertThat(receipt.getAcceptedRecipients()).containsExactlyElementsOf(recipients.stream().map(Recipient::getAddress).collect(toList()));
        assertThat(relay.messages()).hasSize(before + 1);
    }

    private static void assertCommands(final RecordingSmtpServer relay, final int start, final List<Recipient> recipients) {
        assertThat(relay.commands().stream().skip(start)).filteredOn(command -> command.startsWith("RCPT TO:"))
                .containsExactlyElementsOf(recipients.stream().map(GroupDeliveryContractTest::command).collect(toList()));
    }

    private static String command(final Recipient recipient) {
        final var options = recipient.getDeliveryStatusNotificationNotifyOptions();
        final String notify = options.isEmpty() ? "" : " NOTIFY=" + options.iterator().next();
        return "RCPT TO:<" + recipient.getAddress() + ">" + notify + " ORCPT=rfc822;" + recipient.getAddress();
    }

    private static Recipient mailbox(final String address, final NotifyOption... options) {
        return new Recipient(null, address, null, null, List.of(options));
    }

    private static SimpleJavaMail locked() {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of("simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
    }

    private Mailer offline() {
        return mail.mailerBuilder().withProperty("mail.from", "sender@example.org")
                .withTransportModeLoggingOnly(true).withValidationConfig(warningsOnly()).buildMailer();
    }

    private static RecordingSmtpServer relay() throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250-localhost\r\n250 DSN");
            connection.acceptMessages(peer);
        });
    }

    private static MailerRegularBuilder<?> sender(final SimpleJavaMail factory, final RecordingSmtpServer relay) {
        return factory.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                .withProperty("mail.from", "sender@example.org")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withValidationConfig(warningsOnly());
    }

    private static ValidationConfig warningsOnly() {
        return ValidationConfig.builder().withClientValidationWarningsOnly(true).build();
    }
}
