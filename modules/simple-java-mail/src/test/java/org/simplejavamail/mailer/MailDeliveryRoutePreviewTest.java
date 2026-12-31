package org.simplejavamail.mailer;

import jakarta.mail.Message.RecipientType;
import jakarta.mail.util.ByteArrayDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailProperty;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.OpenPgpEncryptionConfig;
import org.simplejavamail.api.mailer.MailDeliveryRoutePreview;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.config.ConfigLoader;
import testutil.smtp.RecordingSmtpServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailDeliveryRoutePreviewTest {
    private static final String ARCHIVE = "archive@example.org";
    private final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder()
            .withMap(Map.of("simplejavamail.locked.defaults.bcc.address", ARCHIVE)).load());
    private final SimpleJavaMail independent = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

    @Test
    void canDeferBeforeReadingTheInvoiceOrSigningIt() throws Exception {
        final var unreadable = new ByteArrayDataSource(new byte[0], "application/pdf") {
            @Override public InputStream getInputStream() { throw new AssertionError("read the attachment"); }
        };
        final Email invoice = company.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org")
                .withOverrideReceivers(company.recipientBuilder().to("qa@example.org"))
                .withAttachment("invoice.pdf", unreadable)
                .signWithDomainKey(DkimConfig.builder().dkimPrivateKeyData("unused")
                        .dkimSigningDomain("example.org").dkimSelector("test").build()).buildEmail();
        try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(invoice);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress).containsExactly("qa@example.org", ARCHIVE);
            assertThat(envelope.getSender()).isNull();
            assertThat(invoice.getId()).isNull();
            assertThat(invoice.getRecipients()).hasSize(1);
        }
    }

    @Test
    void reportDifferentClusterMembersAndTheFailoverCopyEvenOnTheSameHost() throws Exception {
        final UUID cluster = UUID.randomUUID();
        final var pooled = ConnectionPoolConfig.builder().withCoreSize(0).withClusterKey(cluster).build();
        final Email copy = independent.emailBuilder().startingBlank().bcc("operator@example.org").buildEmail();
        try (Mailer secondary = independent.mailerBuilder().withSMTPServer("localhost", 2527)
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                     .withEmailDefaults(copy).buildMailer();
             Mailer primary = company.mailerBuilder().withSMTPServer("localhost", 2525).withConnectionPoolConfig(pooled)
                     .withFailoverMailer(secondary, FailoverPolicy.builder().build()).buildMailer();
             Mailer peer = company.mailerBuilder().withSMTPServer("localhost", 2526).withConnectionPoolConfig(pooled).buildMailer()) {
            final Email email = invoice();
            final var report = primary.previewDeliveryRoutes(email);
            assertThat(report.getRoutes()).hasSize(3);
            assertThat(report.getCommonDeliveryEnvelope()).isEmpty();
            assertThatThrownBy(() -> primary.previewDeliveryEnvelope(email)).hasMessageContaining("previewDeliveryRoutes");
            final var failover = report.getRoutes().stream().filter(r -> r.getSmtpPort() == 2527).findFirst().orElseThrow();
            assertThat(failover.getResult().orElseThrow().getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("buyer@example.org", "operator@example.org", ARCHIVE);
            assertThat(secondary.rehearse(email).getEnvelopeRecipients()).doesNotContain(ARCHIVE);
            assertThat(peer.previewDeliveryEnvelope(email)).isEqualTo(primary.rehearse(email).getDeliveryEnvelope());
            assertThat(report.toString()).doesNotContain(ARCHIVE);
        }
    }

    @Test
    void exactBytesKeepTheirDeliveryListAndAcquireOnlyRequiredCopies() throws Exception {
        final Email exact = company.emailBuilder().startingFromExactEml(
                "From: sender@example.org\r\nTo: visible@example.org\r\n\r\nMessage\r\n".getBytes(US_ASCII))
                .withEnvelopeRecipients("hidden@example.org", "hidden@example.org").buildEmail();
        try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true)
                .withEmailDefaults(company.emailBuilder().startingBlank().cc("ordinary@example.org").buildEmail()).buildMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(exact);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("hidden@example.org", "hidden@example.org", ARCHIVE);
            assertThat(envelope).isEqualTo(mailer.rehearse(exact).getDeliveryEnvelope());
            assertThat(exact.getDeliveryEnvelope().getRecipients()).hasSize(2);
        }
    }

    @Test
    void namedRoutesWithDifferentSendersCanCostTheSameAndBecomeInterchangeableAfterSuppression() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.failover.mailer", "alternate",
                "simplejavamail.mailers.alternate.smtp.host", "localhost",
                "simplejavamail.mailers.alternate.smtp.port", 2527,
                "simplejavamail.mailers.alternate.defaults.connectionpool.coresize", 0,
                "simplejavamail.mailers.alternate.defaults.bounceto.address", "returns@example.org")).load());
        final var draft = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org");
        try (Mailer primary = mail.mailerBuilder().withSMTPServer("localhost", 2525)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            final var routes = primary.previewDeliveryRoutes(draft.buildEmail());
            assertThat(routes.getCommonDeliveryEnvelope()).isEmpty();
            assertThat(routes.getRoutes()).hasSize(2).allSatisfy(r -> assertThat(r.getResult().orElseThrow().getRecipients()).hasSize(1));
            assertThat(routes.getRoutes().get(1).getConfiguredName()).isEqualTo("alternate");
            assertThat(routes.getRoutes().get(1).getResult().orElseThrow().getSender()).isEqualTo("returns@example.org");
            final var suppressed = draft.withTemplateOptions(draft.getTemplateOptions().toBuilder().ignoringDefaults().build()).buildEmail();
            assertThat(primary.previewDeliveryEnvelope(suppressed).getSender()).isNull();
        }
    }

    @Test
    void detachedPreviewSurvivesItsRouteAndTheOriginalAttachment() throws Exception {
        final var buffer = new ByteArrayOutputStream();
        try (Mailer sender = company.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
             var output = new ObjectOutputStream(buffer)) {
            final var draft = company.emailBuilder().copying(invoice()).withAttachment("invoice.txt",
                    new ByteArrayDataSource(new byte[0], "text/plain") {
                        @Override public InputStream getInputStream() { throw new AssertionError("read attachment"); }
                    }).buildEmail();
            output.writeObject(sender.previewDeliveryRoutes(draft));
        }
        try (var input = new ObjectInputStream(new ByteArrayInputStream(buffer.toByteArray()))) {
            final var restored = (MailDeliveryRoutePreview) input.readObject();
            assertThat(restored.getCommonDeliveryEnvelope().orElseThrow().getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("buyer@example.org", ARCHIVE);
            assertThatThrownBy(restored.getRoutes()::clear).isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void aNewsAddressCannotMasqueradeAsAMailbox() throws Exception {
        final Email news = independent.emailBuilder().copying(invoice()).withHeader("Newsgroups", ARCHIVE).buildEmail();
        try (Mailer mailer = independent.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final var result = mailer.previewDeliveryRoutes(news);
            assertThat(result.getCommonDeliveryEnvelope()).isEmpty();
            assertThat(result.getRoutes().get(0).getFailureDescription()).isNotBlank();
        }
    }

    @Test
    void aGroupMemberCanSatisfyAnArchiveLockWithoutLosingDeliberateDuplicates() throws Exception {
        final Recipient group = new Recipient(null, "Orders: buyer@example.org, archive@example.org, archive@example.org;", null, null);
        final Email redirected = company.emailBuilder().copying(invoice()).withOverrideReceivers(group).buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(redirected);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("buyer@example.org", ARCHIVE, ARCHIVE);
            assertThat(mailer.rehearse(redirected).getDeliveryEnvelope()).isEqualTo(envelope);
        }
    }

    @Test
    void aVisibleGroupCanCoverAnArchiveWithoutRewritingTheHeader() throws Exception {
        final Recipient team = new Recipient(null, "Orders: buyer@example.org, archive@example.org;", RecipientType.TO, null);
        final var draft = company.emailBuilder().startingBlank().from("orders@example.org").withRecipients(team)
                .withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().build()).withPlainText("Order").buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var rehearsal = mailer.rehearse(draft);
            assertThat(rehearsal.getEffectiveEmail().getToRecipients()).containsExactly(team);
            assertThat(rehearsal.getEnvelopeRecipients()).containsExactly("buyer@example.org", ARCHIVE);
            assertThat(mailer.previewDeliveryEnvelope(draft)).isEqualTo(rehearsal.getDeliveryEnvelope());
        }
    }

    @Test
    void aPrivateGroupKeepsItsNotificationChoiceWhenRedirected() throws Exception {
        final Recipient group = new Recipient(null, "Copies: archive@example.org;", RecipientType.BCC, null,
                List.of(NotifyOption.NEVER));
        final var draft = company.emailBuilder().copying(invoice()).withRecipients(group)
                .withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().build())
                .withOverrideReceivers(company.recipientBuilder().to("qa@example.org")).buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(draft);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress).containsExactly("qa@example.org", ARCHIVE);
            assertThat(envelope.getRecipients().get(1).getDeliveryStatusNotificationNotifyOptions()).containsExactly(NotifyOption.NEVER);
            assertThat(mailer.rehearse(draft).getDeliveryEnvelope()).isEqualTo(envelope);
        }
    }

    @Test
    void groupedArchiveHasTheSameCostInPreviewProbeAndSubmission() throws Exception {
        final Recipient group = new Recipient(null, "Orders: buyer@example.org, archive@example.org;", null, null);
        final Email redirected = company.emailBuilder().copying(invoice()).withOverrideReceivers(group).buildEmail();
        try (RecordingSmtpServer relay = new RecordingSmtpServer();
             Mailer mailer = company.mailerBuilder().withSMTPServer("localhost", relay.port())
                     .withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                     .withValidationConfig(ValidationConfig.builder().withClientValidationWarningsOnly(true).build()).buildMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(redirected);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress).containsExactly("buyer@example.org", ARCHIVE);
            final var probe = mailer.sync().probe().recipients(redirected);
            assertThat(probe.isSuccessful()).as(probe.getFailureDescription()).isTrue();
            assertThat(probe.getRecipientResults()).extracting(r -> r.getEnvelopeAddress()).containsExactly("buyer@example.org", ARCHIVE);
            assertThat(relay.messages()).isEmpty();
            assertThat(mailer.sync().sendMail(redirected).getAcceptedRecipients()).containsExactly("buyer@example.org", ARCHIVE);
            assertThat(relay.commands()).filteredOn(command -> command.startsWith("RCPT TO:"))
                    .containsExactly("RCPT TO:<buyer@example.org>", "RCPT TO:<archive@example.org>",
                            "RCPT TO:<buyer@example.org>", "RCPT TO:<archive@example.org>");
            assertThat(relay.messages()).hasSize(1);
        }
    }

    @Test
    void aProtectionConflictStopsEveryRouteBeforeAuthentication() throws Exception {
        final var secured = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.smime.encryption.certificate", "src/test/resources/pkcs12/smime_test_user.pem.standard.crt")).load());
        final var draft = independent.emailBuilder().copying(invoice()).encryptWithOpenPgp(
                OpenPgpEncryptionConfig.builder().addRecipientPublicKeyRing(new byte[]{1}).build()).buildEmail();
        final var requests = new AtomicInteger();
        final var builder = secured.mailerBuilder().withSMTPServer("localhost", 1, "operator")
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                    requests.incrementAndGet();
                    throw new IllegalStateException("Stop before connecting");
                });
        try (Mailer peer = builder.buildMailer();
             Mailer primary = builder.withFailoverMailer(peer, FailoverPolicy.builder().build()).buildMailer()) {
            assertThatThrownBy(() -> primary.rehearse(draft, false)).hasMessageContaining("S/MIME and OpenPGP");
            final var routes = primary.previewDeliveryRoutes(draft).getRoutes();
            final var probes = primary.sync().probe().withAuthentication().allRoutes().recipients(draft).getRoutes();
            assertThat(requests).hasValue(0);
            assertThat(routes).hasSize(2).allSatisfy(route -> {
                assertThat(route.getResult()).isEmpty();
                assertThat(route.getFailureDescription()).contains("S/MIME", "OpenPGP");
            });
            assertThat(probes).hasSize(2).allSatisfy(route ->
                    assertThat(route.getResult().orElseThrow().getFailureDescription()).contains("S/MIME", "OpenPGP"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"archive@EXAMPLE.ORG", "Copies: archive@EXAMPLE.ORG;", "archive@example.org "})
    void equivalentArchiveMailboxesStayPrivateAndCostOnePlace(final String address) throws Exception {
        final var copy = new Recipient(null, address, RecipientType.BCC, null);
        final var draft = company.emailBuilder().copying(invoice()).withRecipients(copy).buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(draft);
            final var rehearsal = mailer.rehearse(draft);
            assertThat(envelope.getRecipients()).hasSize(2);
            assertThat(rehearsal.getDeliveryEnvelope()).isEqualTo(envelope);
            assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).doesNotContainIgnoringCase("bcc:", ARCHIVE);
            assertThat(company.integration().finalizeForQueue(rehearsal).getDeliveryEnvelope()).isEqualTo(envelope);
        }
    }

    @Test
    void aRedirectCarriesTheSamePrivateMailboxAsHeaderBasedDelivery() throws Exception {
        final var copy = new Recipient(null, "archive@EXAMPLE.ORG ", RecipientType.BCC, null);
        final var redirect = company.emailBuilder().copying(invoice()).withRecipients(copy)
                .withOverrideReceivers(company.recipientBuilder().to("redirect@example.org")).buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var envelope = mailer.previewDeliveryEnvelope(redirect);
            assertThat(envelope.getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("redirect@example.org", "archive@EXAMPLE.ORG");
            assertThat(mailer.rehearse(redirect).getDeliveryEnvelope()).isEqualTo(envelope);
            assertThat(redirect.getBccRecipients()).containsExactly(copy);
        }
    }

    @Test
    void archiveMatchingDoesNotChangeOtherAddressLocks() throws Exception {
        final var locked = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.defaults.replyto.address", "reply@example.org")).load());
        final var draft = independent.emailBuilder().copying(invoice()).withReplyTo("reply@EXAMPLE.ORG")
                .withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().build()).buildEmail();
        try (Mailer mailer = locked.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final var completed = mailer.getEmailGovernance().produceEmailApplyingDefaultsAndOverrides(draft);
            assertThat(completed.getReplyToRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("reply@EXAMPLE.ORG", "reply@example.org");
        }
    }

    @Test
    void archiveMatchingPreservesMailboxLocalPartCase() throws Exception {
        final var draft = company.emailBuilder().copying(invoice()).bcc("Archive@example.org").buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var rehearsal = mailer.rehearse(draft);
            assertThat(rehearsal.getEnvelopeRecipients()).containsExactly("buyer@example.org", "Archive@example.org", ARCHIVE);
            assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).contains("Archive@example.org").doesNotContain(ARCHIVE);
        }
    }

    @Test
    void archivedMemberOfABccGroupStaysPrivateAndInPlace() throws Exception {
        final Recipient group = new Recipient(null, "Copies: first@example.org, archive@example.org, last@example.org;", RecipientType.BCC, null);
        final Email copies = company.emailBuilder().copying(invoice()).withRecipients(group).buildEmail();
        try (Mailer mailer = groupMailer()) {
            final var rehearsal = mailer.rehearse(copies);
            assertThat(new String(rehearsal.getEmlBytes(), US_ASCII)).contains("first@example.org", "last@example.org")
                    .doesNotContain(ARCHIVE);
            assertThat(rehearsal.getEnvelopeRecipients()).containsExactly("buyer@example.org", "first@example.org", ARCHIVE, "last@example.org");
            assertThat(mailer.previewDeliveryEnvelope(copies)).isEqualTo(rehearsal.getDeliveryEnvelope());
            assertThat(copies.getBccRecipients()).containsExactly(group);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompletedTemplateDoesNotRepeatMembersOfTheSubmittedBccGroup(final boolean override) throws Exception {
        final Recipient copies = new Recipient(null, "Copies: archive@example.org, auditor@example.org;", RecipientType.BCC, null);
        final Email draft = independent.emailBuilder().copying(invoice()).withRecipients(copies).buildEmail();
        final Email approved = company.emailBuilder().copying(draft).buildEmailCompletedWithDefaultsAndOverrides();
        final List<String> expected = List.of("buyer@example.org", ARCHIVE, "auditor@example.org");
        try (RecordingSmtpServer relay = new RecordingSmtpServer()) {
            final var builder = independent.mailerBuilder().withSMTPServer("localhost", relay.port())
                    .withTransportStrategy(TransportStrategy.SMTP)
                    .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build());
            try (Mailer mailer = (override ? builder.withEmailOverrides(approved) : builder.withEmailDefaults(approved)).buildMailer()) {
                assertThat(mailer.previewDeliveryEnvelope(draft).getRecipients()).extracting(Recipient::getAddress)
                        .containsExactlyElementsOf(expected);
                final var rehearsal = mailer.rehearse(draft);
                assertThat(rehearsal.getEnvelopeRecipients()).containsExactlyElementsOf(expected);
                assertThat(mailer.previewDeliveryEnvelope(rehearsal.getEffectiveEmail())).isEqualTo(rehearsal.getDeliveryEnvelope());

                final var probe = mailer.sync().probe().recipients(draft);
                assertThat(probe.isSuccessful()).as(probe.getFailureDescription()).isTrue();
                assertThat(probe.getRecipientResults()).extracting(r -> r.getEnvelopeAddress()).containsExactlyElementsOf(expected);
                assertThat(relay.messages()).isEmpty();
                assertThat(mailer.sync().sendMail(draft).getAcceptedRecipients()).containsExactlyElementsOf(expected);
                assertThat(relay.commands()).filteredOn(command -> command.startsWith("RCPT TO:"))
                        .containsExactly("RCPT TO:<buyer@example.org>", "RCPT TO:<archive@example.org>", "RCPT TO:<auditor@example.org>",
                                "RCPT TO:<buyer@example.org>", "RCPT TO:<archive@example.org>", "RCPT TO:<auditor@example.org>");
                assertThat(relay.messages()).hasSize(1);

                // The submitted copy displaced the template's archive. Redirecting it must not reinstate that requirement.
                final var redirect = independent.emailBuilder().copying(draft)
                        .withOverrideReceivers(independent.recipientBuilder().to("qa@example.org")).buildEmail();
                assertThat(mailer.rehearse(redirect).getEnvelopeRecipients()).containsExactly("qa@example.org");
                assertThat(draft.getBccRecipients()).containsExactly(copies);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void archiveMatchingPreservesSubmittedDuplicatesAndDifferentNotificationChoices(final boolean override) throws Exception {
        final Recipient group = new Recipient(null, "Copies: archive@example.org, auditor@example.org, auditor@example.org;",
                RecipientType.BCC, null, List.of(NotifyOption.NEVER));
        final Recipient auditor = new Recipient(null, "auditor@example.org", RecipientType.BCC, null, List.of(NotifyOption.NEVER));
        final Email template = company.emailBuilder().startingBlank().withRecipients(auditor).buildEmailCompletedWithDefaultsAndOverrides();
        final var draft = independent.emailBuilder().copying(invoice()).withRecipients(group);
        final var builder = independent.mailerBuilder().withTransportModeLoggingOnly(true)
                .withValidationConfig(ValidationConfig.builder().withClientValidationWarningsOnly(true).build());
        try (Mailer mailer = (override ? builder.withEmailOverrides(template) : builder.withEmailDefaults(template)).buildMailer()) {
            final var prepared = mailer.rehearse(draft.buildEmail());
            final Recipient privateCopy = new Recipient(null, ARCHIVE, RecipientType.BCC, null);
            final Recipient submitted = new Recipient(null, ARCHIVE, RecipientType.BCC, null, List.of(NotifyOption.NEVER));
            assertThat(prepared.getEffectiveEmail().getBccRecipients()).containsExactlyElementsOf(override
                    ? List.of(privateCopy, submitted, auditor, auditor) : List.of(submitted, auditor, auditor, privateCopy));
            assertThat(new String(prepared.getEmlBytes(), US_ASCII)).doesNotContain(ARCHIVE);

            final var skip = EmailTemplateOptions.builder();
            final var options = override ? skip.dontApplyOverrideValueFor(EmailProperty.BCC_RECIPIENTS)
                    : skip.dontApplyDefaultValueFor(EmailProperty.BCC_RECIPIENTS);
            final Email suppressed = draft.withTemplateOptions(options.build()).buildEmail();
            assertThat(mailer.rehearse(suppressed).getEffectiveEmail().getBccRecipients()).containsExactly(group);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCompletedArchiveAndGroupStayStableThroughCopyPreviewAndSubmission(final boolean override) throws Exception {
        final Recipient copies = new Recipient(null, "Copies: archive@example.org, auditor@example.org;", RecipientType.BCC, null);
        final Email template = independent.emailBuilder().startingBlank().withRecipients(copies).buildEmail();
        final Email completed = company.emailBuilder().copying(invoice()).to("buyer@example.org")
                .buildEmailCompletedWithDefaultsAndOverrides();
        try (RecordingSmtpServer relay = new RecordingSmtpServer()) {
            final var builder = independent.mailerBuilder().withSMTPServer("localhost", relay.port())
                    .withTransportStrategy(TransportStrategy.SMTP)
                    .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build());
            try (Mailer mailer = (override ? builder.withEmailOverrides(template) : builder.withEmailDefaults(template)).buildMailer()) {
                final var first = mailer.rehearse(completed);
                Email draft = first.getEffectiveEmail();
                for (int pass = 0; pass < 2; pass++) {
                    final var copy = independent.emailBuilder().copying(draft).buildEmail();
                    assertThat(mailer.previewDeliveryEnvelope(copy)).isEqualTo(first.getDeliveryEnvelope());
                    final var next = mailer.rehearse(copy);
                    assertThat(next.getDeliveryEnvelope()).isEqualTo(first.getDeliveryEnvelope());
                    draft = next.getEffectiveEmail();
                }
                assertThat(first.getEnvelopeRecipients()).containsExactly("buyer@example.org", "buyer@example.org",
                        override ? "auditor@example.org" : ARCHIVE, override ? ARCHIVE : "auditor@example.org");
                assertThat(mailer.sync().sendMail(draft).getAcceptedRecipients()).containsExactlyElementsOf(first.getEnvelopeRecipients());
            }
        }
    }

    @Test
    void aTraversedArchiveSeparatesGroupsBeforeMatchingTheSelectedMailersDefault() throws Exception {
        final Recipient group = new Recipient(null, "Copies: archive@example.org, auditor@example.org;", RecipientType.BCC, null);
        final var defaults = independent.emailBuilder().startingBlank().withRecipients(group).buildEmail();
        final var draft = independent.emailBuilder().copying(invoice()).bcc(ARCHIVE).buildEmail();
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).build();
        try (Mailer peer = independent.mailerBuilder().withSMTPServer("localhost", 2527)
                     .withConnectionPoolConfig(pool).withEmailDefaults(defaults).buildMailer();
             Mailer primary = company.mailerBuilder().withSMTPServer("localhost", 2525).withConnectionPoolConfig(pool)
                     .withFailoverMailer(peer, FailoverPolicy.builder().build()).buildMailer()) {
            final var alternate = primary.previewDeliveryRoutes(draft).getRoutes().get(1);
            assertThat(alternate.getResult().orElseThrow().getRecipients()).extracting(Recipient::getAddress)
                    .containsExactly("buyer@example.org", ARCHIVE, "auditor@example.org");
        }
    }

    @Test
    void aVisibleTemplateArchiveDoesNotSplitTheSubmittedBccGroup() throws Exception {
        final Email visible = company.emailBuilder().startingBlank().to(ARCHIVE)
                .withTemplateOptions(EmailTemplateOptions.builder().dontApplyDefaultValueFor(EmailProperty.BCC_RECIPIENTS).build())
                .buildEmailCompletedWithDefaultsAndOverrides();
        assertThat(visible.getBccRecipients()).isEmpty();
        final Recipient group = new Recipient(null, "Copies: archive@example.org, auditor@example.org;", RecipientType.BCC, null);
        final Email draft = independent.emailBuilder().copying(invoice()).withRecipients(group).buildEmail();
        try (Mailer mailer = independent.mailerBuilder().withTransportModeLoggingOnly(true).withEmailDefaults(visible)
                .withValidationConfig(ValidationConfig.builder().withClientValidationWarningsOnly(true).build()).buildMailer()) {
            assertThat(mailer.rehearse(draft).getEffectiveEmail().getBccRecipients()).containsExactly(group);
        }
    }

    @Test
    void aSuppressedBccGroupIsNeverParsedForAnArchiveLock() throws Exception {
        final Recipient invalid = new Recipient(null, ":one@example.org,two@example.org;", RecipientType.BCC, null);
        final Email template = independent.emailBuilder().startingBlank().withRecipients(invalid).buildEmail();
        final Email draft = company.emailBuilder().copying(invoice()).withTemplateOptions(EmailTemplateOptions.builder()
                .dontApplyDefaultValueFor(EmailProperty.BCC_RECIPIENTS).ignoringOverrides().build()).buildEmail();
        try (Mailer mailer = company.mailerBuilder().withTransportModeLoggingOnly(true)
                .withEmailDefaults(template).withEmailOverrides(template).buildMailer()) {
            assertThat(mailer.rehearse(draft).getEnvelopeRecipients()).containsExactly("buyer@example.org", ARCHIVE);
            assertThat(mailer.previewDeliveryEnvelope(draft)).isEqualTo(mailer.rehearse(draft).getDeliveryEnvelope());
            assertThatThrownBy(() -> mailer.rehearse(invoice())).hasMessageContaining("required recipient");
        }
    }

    private Email invoice() {
        return company.emailBuilder().startingBlank().from("orders@example.org")
                .to("buyer@example.org").withPlainText("Order").buildEmail();
    }

    private Mailer groupMailer() {
        return company.mailerBuilder().withTransportModeLoggingOnly(true)
                .withValidationConfig(ValidationConfig.builder().withClientValidationWarningsOnly(true).build()).buildMailer();
    }
}
