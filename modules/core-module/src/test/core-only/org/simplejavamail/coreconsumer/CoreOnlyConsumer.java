package org.simplejavamail.coreconsumer;

import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.config.MailSendTelemetryConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.converter.config.ImportLimitsConfig;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailProperty;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.IRecipientBuilder;
import org.simplejavamail.api.email.IRecipientsBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.integration.MailJobPreparer;
import org.simplejavamail.api.integration.MailJobProducer;
import org.simplejavamail.api.integration.MailJobWorker;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendProgress;
import org.simplejavamail.api.mailer.MailSendTelemetry;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.config.SimpleJavaMailConfig;

import java.time.Duration;

/** Compile-only application code: bootstrap supplies these core contracts; no main implementation or transport provider is on the compile path. */
public final class CoreOnlyConsumer {
    public static org.simplejavamail.api.mailer.config.TlsConfig approvedRelay(
            final org.simplejavamail.api.mailer.SmtpTlsDetails observed, final java.security.cert.X509Certificate approved) {
        final org.simplejavamail.api.mailer.PublicKeyPinningStatus status = observed.getPublicKeyPinningStatus();
        final String key = observed.getServerPublicKeyPin();
        if (status == org.simplejavamail.api.mailer.PublicKeyPinningStatus.MATCHED && key == null) {
            throw new IllegalStateException("Expected provider key evidence");
        }
        return org.simplejavamail.api.mailer.config.TlsConfig.builder().withServerPublicKeysFromCertificates(approved).build();
    }

    public static void inspectDelivery(final Mailer mailer, final Email email) {
        final var preview = mailer.previewDeliveryRoutes(email);
        preview.getCommonDeliveryEnvelope().ifPresent(envelope -> {
            mailer.sync().probe().withAuthentication().recipients(envelope).getRecipientResults();
            mailer.async().probe().allRoutes().recipients(envelope.getRecipients()).join().getRoutes();
        });
        final var inspection = mailer.sync().probe().allRoutes().connection();
        inspection.getRoutes();
        inspection.isInterrupted();
    }

    public static void reserveOrListen(final Mailer mailer, final Email email) throws InterruptedException {
        final Mailer.Capacity capacity = mailer.capacity();
        try (var registration = capacity.listener().onAsyncCapacity(() -> { }).registerPaused()) {
            registration.pause();
            registration.wakeUp();
            registration.resume();
            final var place = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(1));
            if (place.isPresent()) {
                try (var reservation = place.get()) {
                    final MailSend<MailSubmissionReceipt> sent = reservation.sendMail(email);
                    sent.getCompletion();
                }
            }
            mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount();
            mailer.getAsyncQueueSnapshot().orElseThrow().getPendingCompletionCount();
            registration.closeAsync().join();
        }
    }

    public static boolean canPullFromPooledMailer(final Mailer mailer) {
        final Mailer.Capacity capacity = mailer.capacity();
        capacity.listener().onAdmissionGrantedWhenPoolHasRoom(grant -> PullResult.WAIT_FOR_WORK)
                .clearAdmissionGrantedWhenPoolHasRoom().getOnAdmissionGrantedWhenPoolHasRoom();
        return capacity.hasAsyncCapacity() && capacity.hasPoolCapacity();
    }

    public static void reserveForScheduledJob(final Mailer mailer, final java.util.function.Supplier<Email> compose) {
        mailer.async().sendReservation().reserveIfPoolHasRoom().ifPresent(place -> {
            try (place) {
                place.sendMail(compose.get()).getOutcome();
            }
        });
    }

    public static SmtpDeliveryEnvelope preparedRecipients(final MailIntegration integration, final Email email,
            final jakarta.mail.internet.MimeMessage message) {
        return integration.resolveDeliveryEnvelope(email, message);
    }

    public static Email prepareQueuedEmail(final MailIntegration integration, final Mailer mailer, final byte[] eml) {
        final MailJobPreparer<byte[]> editable = integration.preparerForEditableEml(bytes -> bytes);
        final var rehearsal = mailer.rehearse(editable.prepare(eml));
        final java.util.List<Recipient> deliveryList = rehearsal.getDeliveryEnvelope().getRecipients();
        return integration.finalizeForQueue(rehearsal);
    }

    public static MailSubmissionReceipt restoreQueuedEmail(final MailIntegration integration, final Mailer mailer, final byte[] eml,
            final SmtpDeliveryEnvelope envelope) {
        final MailJobPreparer<byte[]> restore = integration.preparerForExactEml(bytes -> bytes, bytes -> envelope);
        final Email restored = restore.prepare(eml);
        final SmtpDeliveryEnvelope saved = restored.getDeliveryEnvelope();
        if (restored.isDeliveryStatusNotificationRequired() != saved.isDeliveryStatusNotificationRequired()) {
            throw new IllegalStateException("The restored Email and its envelope must agree on mandatory notifications");
        }
        return integration.exactEmlWorker(mailer, (byte[] bytes) -> bytes, job -> saved).send(eml);
    }

    public static MailSend<MailSubmissionReceipt> submitInvoice(final MailIntegration integration,
            final org.simplejavamail.api.mailer.AdmissionGrant grant, final byte[] eml) {
        final MailJobPreparer<byte[]> invoice = integration.preparerForExactEml(bytes -> bytes,
                (bytes, envelope) -> envelope.withEnvelopeRecipients("buyer@example.test"));
        return grant.sendMail(invoice.prepare(eml));
    }

    /** Queue workers, producer acknowledgements and send receipts need only core contracts after bootstrap. */
    public static MailSubmissionReceipt submitQueuedEmail(final MailIntegration integration, final Mailer mailer, final byte[] eml) {
        final MailJobWorker<byte[]> worker = integration.exactEmlWorker(mailer, (byte[] bytes) -> bytes,
                (bytes, envelope) -> envelope.withEnvelopeRecipients("archive@example.test"));
        return worker.send(eml);
    }

    public static java.util.concurrent.CompletionStage<String> queueEmail(final MailIntegration integration, final Email email) {
        final MailJobProducer<java.util.concurrent.CompletionStage<String>> producer = integration.producer(
                draft -> java.util.concurrent.CompletableFuture.completedFuture(draft.getSubject()));
        return producer.enqueue(email);
    }

    /** S/MIME reuse policy is captured configuration; reading it needs no optional module or main implementation. */
    public static Integer smimeCapacity(final SimpleJavaMailConfig config) {
        final Integer supplied = config.get(org.simplejavamail.config.ConfigKeys.SMIME_KEY_CACHE_CAPACITY);
        final Integer selected = config.valueOrProperty(null, org.simplejavamail.config.ConfigKeys.SMIME_KEY_CACHE_CAPACITY,
                org.simplejavamail.config.ConfigLoader.DEFAULT_SMIME_KEY_CACHE_CAPACITY);
        return supplied == null ? selected : supplied;
    }
    /** Import settings and continuing conversion calls need core contracts only. */
    public static Email limitedImport(final ConfiguredEmailConverter converter, final java.io.InputStream source) {
        final ImportLimitsConfig supplied = ImportLimitsConfig.builder().withMaximumInputBytes(25_000_000L)
                .withMaximumPartCount(1000).withMaximumNestingDepth(30).build();
        final ImportLimitsConfig copied = supplied.toBuilder().resetMaximumInputBytes().useConfiguredMaximumPartCount().build();
        final ConfiguredEmailConverter.EmlConversion conversion = converter.fromEml(source).withImportLimitsConfig(copied);
        final Long bytes = conversion.getImportLimitsConfig().getMaximumInputBytes();
        final Integer parts = conversion.getImportLimitsConfig().getMaximumPartCount();
        final Integer depth = conversion.getImportLimitsConfig().getMaximumNestingDepth();
        return conversion.useConfiguredImportLimitsConfig().withImportLimitsConfig(supplied).toEmail();
    }

    /** The same supplied group is available on native MIME and Outlook stages without another conversion overload. */
    public static void importLimitStages(final ConfiguredEmailConverter converter, final jakarta.mail.internet.MimeMessage message,
            final java.nio.file.Path msg, final SimpleJavaMailConfig config) {
        final ImportLimitsConfig traversal = ImportLimitsConfig.builder().withMaximumPartCount(1).withMaximumNestingDepth(1).build();
        converter.fromMimeMessage(message).withImportLimitsConfig(traversal).getImportLimitsConfig();
        converter.fromMimeMessage(message).useConfiguredImportLimitsConfig();
        converter.fromOutlookMsg(msg).withImportLimitsConfig(traversal).getImportLimitsConfig();
        converter.fromOutlookMsg(msg).useConfiguredImportLimitsConfig();
        final Long bytes = config.get(org.simplejavamail.config.ConfigKeys.IMPORT_MAXIMUM_INPUT_BYTES);
        final Integer parts = config.get(org.simplejavamail.config.ConfigKeys.IMPORT_MAXIMUM_PART_COUNT);
        final Integer depth = config.get(org.simplejavamail.config.ConfigKeys.IMPORT_MAXIMUM_NESTING_DEPTH);
    }

    /** Unknown S/MIME processing facts are available through core read contracts without loading the optional implementation. */
    public static boolean unknownSmime(final Email email) {
        return !email.getInspection().getSmime().isInspectionComplete();
    }

    /** SJM-owned attachment reads expose the common operational failure contract without checked I/O. */
    public static String readAttachment(final org.simplejavamail.api.email.AttachmentResource attachment) {
        final byte[] bytes = attachment.readAllBytes();
        final String utf8 = attachment.readAllData();
        return bytes.length + utf8 + attachment.readAllData(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Caller-owned streams retain Java's checked I/O contract through acquisition, consumption and closure. */
    public static byte[] streamAttachment(final org.simplejavamail.api.email.AttachmentResource attachment) throws java.io.IOException {
        try (java.io.InputStream input = attachment.openStream()) {
            return input.readAllBytes();
        }
    }

    /** Body construction and inspection continue through core contracts without a main-module dependency. */
    public static String inspectBodies(final org.simplejavamail.api.email.EmailPopulatingBuilder builder,
            final java.io.File file, final java.nio.file.Path path) {
        builder.withPlainText("body").prependPlainText(file).appendPlainText(path).appendPlainText("suffix")
                .withHTMLText("<p>body</p>").prependHTMLText(file).appendHTMLText(path).appendHTMLText("<hr>")
                .withCalendarText(org.simplejavamail.api.email.CalendarMethod.REQUEST, "calendar");
        return builder.getPlainText() + builder.getHTMLText() + builder.getCalendarText();
    }

    /** Continuing application reads use invariant schema keys with core and its declared API dependencies only. */
    public static java.time.Duration inspectTypedConfiguration(final SimpleJavaMailConfig config) {
        final Integer port = config.get(org.simplejavamail.config.ConfigKeys.SMTP_PORT);
        final java.time.Duration timeout = config.get(org.simplejavamail.config.ConfigKeys.SESSION_TIMEOUT);
        final java.time.Duration connect = config.get(org.simplejavamail.config.ConfigKeys.CONNECT_TIMEOUT);
        final java.time.Duration read = config.get(org.simplejavamail.config.ConfigKeys.READ_TIMEOUT);
        final java.time.Duration write = config.get(org.simplejavamail.config.ConfigKeys.WRITE_TIMEOUT);
        final java.util.Map<String, String> extras = config.get(org.simplejavamail.config.ConfigKeys.EXTRA_PROPERTIES);
        final java.util.Map<String, SimpleJavaMailConfig> named = config.get(org.simplejavamail.config.ConfigKeys.NAMED_MAILERS);
        config.hasProperty(org.simplejavamail.config.ConfigKeys.SMTP_PORT);
        config.getPropertySource(org.simplejavamail.config.ConfigKeys.SESSION_TIMEOUT);
        return config.valueOrProperty(timeout, org.simplejavamail.config.ConfigKeys.SESSION_TIMEOUT, java.time.Duration.ofSeconds(30));
    }

    /** The public Mailer type supports ordinary scoped ownership without a broad throws Exception declaration. */
    public static void finishOwnedMailer(final Mailer mailer) throws java.util.concurrent.ExecutionException, InterruptedException {
        try (Mailer owned = mailer) {
            owned.getTransportStrategy();
        }
    }

    /** OAuth2 over implicit TLS uses existing core-owned configuration and provider contracts. */
    public static MailerRegularBuilder<?> implicitTlsOAuth2(final MailerRegularBuilder<?> builder,
            final org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider tokens) {
        return builder.withTransportStrategy(org.simplejavamail.api.mailer.config.TransportStrategy.SMTPS_OAUTH2)
                .withOAuth2AccessTokenProvider(tokens);
    }

    /** Generic failure handling needs only core, including optional receipts and the typed classification. */
    public static org.simplejavamail.api.mailer.MailFailureKind sendAndInspectFailure(final Mailer mailer, final Email email) {
        try {
            final MailSubmissionReceipt receipt = mailer.sync().sendMail(email);
            receipt.isAcceptedForAtLeastOneRecipient();
            receipt.isFullyAcceptedForSubmission();
            return null;
        } catch (org.simplejavamail.MailException failure) {
            final java.util.Optional<MailSubmissionReceipt> receipt = failure.getSubmissionReceipt();
            receipt.ifPresent(facts -> facts.isFullyAcceptedForSubmission());
            failure.getCause();
            return failure.getKind();
        }
    }

    public static Mailer inspectFailover(final MailerRegularBuilder<?> builder) {
        final org.simplejavamail.api.mailer.config.FailoverPolicy policy = builder.getFailoverPolicy();
        if (policy != null) {
            policy.getPrimaryRecheckInterval();
        }
        return builder.getFailoverMailer();
    }

    public static void inspectIncompleteConfiguration() {
        final SmtpDeliveryOptions.Builder delivery = SmtpDeliveryOptions.builder().fixingEnvelopeId("");
        delivery.getEnvelopeId();
        delivery.withDeliveryStatusNotificationNotifyOptions(
                org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.NEVER,
                org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.FAILURE)
                .getDeliveryStatusNotificationNotifyOptions();
        delivery.getDeliveryStatusNotificationReturnOption();
        org.simplejavamail.api.mailer.config.MailSendRetryPolicy.builder().withMaximumAttempts(3).getRetryDelay();
        org.simplejavamail.api.mailer.config.FailoverPolicy.builder().getPrimaryMaximumRecheckInterval();
        org.simplejavamail.api.email.config.DkimConfig.builder().clearSigningAlgorithm().getSigningAlgorithm();
        org.simplejavamail.api.email.config.SmimeSigningConfig.builder().clearSignatureAlgorithm().getSignatureAlgorithm();
        org.simplejavamail.api.email.config.SmimeEncryptionConfig.builder().clearCipherAlgorithm().getCipherAlgorithm();
        org.simplejavamail.api.email.config.DeliveryStatusNotification.builder().clearNotifyOptions().getNotifyOptions();
        org.simplejavamail.api.email.config.DeliveryStatusNotification.builder().clearReturnOption().getReturnOption();
        org.simplejavamail.api.email.config.DeliveryStatusNotification.builder().clearEnvelopeId().getEnvelopeId();
        org.simplejavamail.api.mailer.config.Pkcs12Config.builder().getPkcs12StoreData();
        org.simplejavamail.api.mailer.config.Pkcs12Config.builder().getStorePassword();
        org.simplejavamail.api.mailer.config.Pkcs12Config.builder().getKeyAlias();
        org.simplejavamail.api.mailer.config.Pkcs12Config.builder().getKeyPassword();
        org.simplejavamail.api.email.config.OpenPgpSigningConfig.builder().getSecretKeyRing();
        org.simplejavamail.api.email.config.OpenPgpSigningConfig.builder().getPassphrase();
        org.simplejavamail.api.email.config.OpenPgpSigningConfig.builder().getSigningKeyId();
        org.simplejavamail.api.email.config.OpenPgpSigningConfig.builder().getHashAlgorithm();
        org.simplejavamail.api.email.config.OpenPgpEncryptionConfig.builder().clearRecipientPublicKeyRings().getRecipientPublicKeyRings();
        org.simplejavamail.api.email.config.OpenPgpEncryptionConfig.builder().getSymmetricAlgorithm();
        org.simplejavamail.api.email.config.OpenPgpReceiveConfig.builder().clearVerificationKeyRings().getVerificationKeyRings();
        org.simplejavamail.api.email.config.OpenPgpReceiveConfig.builder().clearDecryptionKeyRings().getDecryptionKeyRings();
        org.simplejavamail.api.email.config.OpenPgpReceiveConfig.builder().clearPassphraseProvider().getPassphraseProvider();
    }

    public static java.time.Duration inspectCommonTimeout(final org.simplejavamail.api.mailer.config.OperationalConfig configuration) {
        return configuration.getSessionTimeout();
    }

    /** Connection conflict handling and completed inspection remain core-owned application contracts. */
    public static org.simplejavamail.api.mailer.config.ConnectionConflictPolicy configureConnectionConflicts(final MailerRegularBuilder<?> builder,
            final org.simplejavamail.api.mailer.config.OperationalConfig configuration, final SimpleJavaMailConfig factoryConfiguration) {
        builder.getConnectionConflictPolicy();
        builder.withConnectionConflictPolicy(org.simplejavamail.api.mailer.config.ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES)
                .resetConnectionConflictPolicy().useConfiguredConnectionConflictPolicy();
        final org.simplejavamail.api.mailer.config.ConnectionConflictPolicy configured = factoryConfiguration.get(
                org.simplejavamail.config.ConfigKeys.CONNECTION_CONFLICT_POLICY);
        return configuration.getConnectionConflictPolicy();
    }

    /** Socket timeout configuration and effective inspection need only core and its declared API dependencies. */
    public static org.simplejavamail.api.mailer.config.ConnectionConfig configureSocketTimeouts(final MailerRegularBuilder<?> builder) {
        final org.simplejavamail.api.mailer.config.ConnectionConfig.Builder choices =
                org.simplejavamail.api.mailer.config.ConnectionConfig.builder().withSessionTimeout(java.time.Duration.ofSeconds(30))
                        .withConnectTimeout(java.time.Duration.ofSeconds(10)).withReadTimeout(java.time.Duration.ofSeconds(45))
                        .withWriteTimeout(java.time.Duration.ofSeconds(20));
        choices.getConnectTimeout();
        choices.getReadTimeout();
        choices.getWriteTimeout();
        choices.getSessionTimeout();
        final org.simplejavamail.api.mailer.config.ConnectionConfig configuration = choices.build();
        configuration.getConnectTimeout();
        configuration.getReadTimeout();
        configuration.getWriteTimeout();
        configuration.getSessionTimeout();
        builder.withConnectionConfig(configuration);
        configuration.toBuilder().resetConnectTimeout().useConfiguredConnectTimeout()
                .resetReadTimeout().useConfiguredReadTimeout().resetWriteTimeout().useConfiguredWriteTimeout()
                .resetSessionTimeout().useConfiguredSessionTimeout().build();
        return configuration;
    }

    public static void inspectSocketTimeouts(final org.simplejavamail.api.mailer.config.OperationalConfig configuration) {
        final java.time.Duration connect = configuration.getConnectTimeout();
        final java.time.Duration read = configuration.getReadTimeout();
        final java.time.Duration write = configuration.getWriteTimeout();
        final java.time.Duration common = configuration.getSessionTimeout();
    }

    public static java.util.Collection<Recipient> resetGroupPolicies(final IRecipientsBuilder group) {
        return group.resetSmimeCertificatePolicy().resetDeliveryStatusNotificationNotifyPolicy().buildRecipients();
    }

    public static void fluentConversion(final ConfiguredEmailConverter converter, final Email email,
            final jakarta.mail.Session session, final jakarta.mail.internet.MimeMessage message) {
        converter.fromEml("From: sender@example.org\r\nTo: reader@example.org\r\n\r\nBody")
                .withFetchAttachmentData(false).toEmail();
        converter.fromEmail(email).withSession(session).toEmlBytes();
        converter.fromMimeMessage(message).toEml();
    }

    public static void sendInScopeAndClose(final Mailer mailer, final Email email) throws Exception {
        mailer.withOpenConnection(sender -> {
            sender.sendMail(email);
            final MailSubmissionReceipt receipt = sender.sendMail(email);
            receipt.getStatus();
        });
        final java.util.concurrent.CompletableFuture<Void> closing = mailer.closeAsync();
        closing.thenRun(() -> { });
    }

    public static String inspectDeliveryReport(final Email notification) {
        final org.simplejavamail.api.email.DeliveryStatusReport report = notification.getDeliveryStatusReport();
        if (report == null) return "No delivery report";
        final org.simplejavamail.api.email.ReportedMailServer server = report.getReportingServer();
        if (server != null) {
            server.getType();
            server.getName();
        }
        for (final org.simplejavamail.api.email.RecipientDeliveryReport recipient : report.getRecipients()) {
            final org.simplejavamail.api.email.ReportedRecipient address = recipient.getFinalRecipient();
            if (address != null) {
                address.getType();
                address.getAddress();
                final Recipient mailbox = address.getMailbox();
                if (mailbox != null) mailbox.getName();
            }
            final org.simplejavamail.api.email.EnhancedStatusCode status = recipient.getStatusCode();
            if (status != null) {
                status.getStatusClass();
                status.getSubject();
                status.getDetail();
                status.isSuccess();
                status.isTemporaryFailure();
                status.isPermanentFailure();
            }
            final org.simplejavamail.api.email.DeliveryDiagnostic diagnostic = recipient.getDiagnostic();
            if (diagnostic != null) {
                diagnostic.getType();
                diagnostic.getText();
                diagnostic.getSmtpResponse();
            }
            recipient.getAction();
            recipient.getRetryUntil();
        }
        return report.toString();
    }

    public static Mailer configureTelemetry(final MailerRegularBuilder<?> builder, final MailSendTelemetry telemetry) {
        final MailSendTelemetryConfig configuration = MailSendTelemetryConfig.builder()
                .withIntegration(telemetry).withEnabled(true).withSmtpEndpointAttributes(true).build();
        builder.withTelemetryConfig(configuration);
        builder.getTelemetryConfig().getSmtpEndpointAttributes();
        builder.withTelemetryConfig(configuration.toBuilder().resetSmtpEndpointAttributes().useConfiguredSmtpEndpointAttributes().build());
        final Mailer mailer = builder.buildMailer();
        mailer.getOperationalConfig().getTelemetryConfig().getEnabled();
        mailer.getOperationalConfig().getTelemetryConfig().getSmtpEndpointAttributes();
        return mailer;
    }

    public static MailSend<MailSubmissionReceipt> composeAndSend(final EmailStartingBuilder emails, final MailerRegularBuilder mailers,
            final IRecipientBuilder recipientBuilder, final IRecipientsBuilder groupBuilder) {
        final Recipient recipient = recipientBuilder.to("Reader", "reader@example.org");
        groupBuilder.withRecipient("archive@example.org", RecipientType.BCC).buildRecipients();
        final Email email = emails.startingBlank().from("sender@example.org").withRecipients(recipient)
                .withTemplateOptions(EmailTemplateOptions.builder().dontApplyDefaultValueFor(EmailProperty.SUBJECT).build()).withSubject("Core API consumer").buildEmail();
        final Mailer mailer = mailers.withSendHandlers(MailSendHandlers.builder()
                .withResultObserver(CoreOnlyConsumer::inspect).clearResultObserver().withResultObserver(CoreOnlyConsumer::inspect)
                .withProgressObserver(CoreOnlyConsumer::inspectProgress).clearProgressObserver().withProgressObserver(CoreOnlyConsumer::inspectProgress).build())
                .withSendIdGenerator(java.util.UUID::randomUUID)
                .withSendHandlersFactory(id -> MailSendHandlers.builder().withResultObserver(outcome -> {
                    if (!id.equals(outcome.getObservationId())) { throw new AssertionError("Send identity changed"); }
                }).build())
                .buildMailer();
        return mailer.async().sendMail(email);
    }

    public static String inspect(final MailSendOutcome outcome) {
        if (outcome.getAdmissionRejectionReason() != null) {
            return outcome.getAdmissionRejectionReason().name();
        }
        final boolean confirmed = outcome.isSuccessfulAndFullyAccepted();
        final java.util.UUID observationId = outcome.getObservationId();
        outcome.getSubmissionReceipt().flatMap(MailSubmissionReceipt::getSmtpResponse)
                .flatMap(org.simplejavamail.api.mailer.SmtpServerResponse::getEnhancedStatusCode)
                .ifPresent(status -> {
                    status.isTemporaryFailure();
                    status.getSubject();
                    status.getDetail();
                });
        return outcome.getDiagnostics().map(CoreOnlyConsumer::inspect).orElse("No diagnostics");
    }

    private static void inspectProgress(final MailSendProgress progress) {
        progress.getObservationId().toString();
        progress.getObservedAt().toEpochMilli();
        progress.getElapsed().toNanos();
        progress.getStage().name();
        // A dashboard can label known details while still displaying future categories without an exhaustive switch.
        switch (progress.getStage()) {
            case WAITING_FOR_GREETING:
            case AUTHENTICATING:
            case SUBMITTING_RECIPIENTS:
                progress.getElapsed().toMillis();
                break;
            default:
                progress.getStage().toString();
        }
        final Long written = progress.getBytesWritten();
        final Long total = progress.getTotalBytes();
        if (written != null && total != null) {
            written.compareTo(total);
        }
    }

    private static String inspect(final MailSendDiagnostics report) {
        report.getConnectionHistory().forEach(step -> {
            final java.time.Duration elapsed = step.getElapsed();
            if (elapsed != null) {
                elapsed.toNanos();
            }
        });
        report.getSubmissionHistory().forEach(step -> step.getSubmissionStatus().name());
        final java.time.Duration elapsed = report.getPreparation().getElapsed();
        return elapsed != null ? elapsed.toString() : report.getPreparation().getUnavailableReason();
    }

    public static Email convert(final ConfiguredEmailConverter converter, final SimpleJavaMailConfig config) {
        config.getDiagnostics().getGroups().forEach(group -> config.getDiagnostics().getProperties(group));
        return converter.fromEml("From: sender@example.org\r\nTo: reader@example.org\r\n\r\nBody").toEmail();
    }

    public static boolean inspectOpenPgp(final org.simplejavamail.api.email.ProtectionInspection details) {
        for (org.simplejavamail.api.email.SignatureObservation signature : details.getSignatures()) {
            signature.getSignerKeyId();
            signature.getSigningKeyFingerprint();
            signature.getSignatureAlgorithm();
            signature.getHashAlgorithm();
            signature.getFailureReason();
            if (signature.getStatus() != org.simplejavamail.api.email.SignatureVerification.VERIFIED) return false;
        }
        return details.isInspectionComplete() && !details.getSignatures().isEmpty();
    }

    /** Partner approval and one-value assessment compile and run with core only; they perform no input reads or cryptography. */
    public static org.simplejavamail.api.email.ProtectionCheck assessDocument(final Email email,
            final java.security.cert.X509Certificate current, final java.security.cert.X509Certificate replacement) {
        final org.simplejavamail.api.email.ApprovedSigners approved = org.simplejavamail.api.email.ApprovedSigners.builder()
                .addSmimeCertificate(current).addSmimeCertificate(replacement).build();
        final org.simplejavamail.api.email.ProtectionRequirements requirements = org.simplejavamail.api.email.ProtectionRequirements.builder()
                .requireVerifiedSignatureFrom(approved).requireDecryptedContent().build();
        final org.simplejavamail.api.email.ValueInspection document = email.getInspection().getAttachment(0);
        document.getOrigin();
        document.getDerivation();
        document.getAvailability();
        document.getSources();
        document.getSignatureStatus();
        document.getEncryptionStatus();
        document.isSignatureInspectionComplete();
        email.getAttachments().get(0).getEmail();
        email.getInspection().getOriginalMessage();
        email.getInspection().getOriginalAttachment(0);
        return requirements.check(document);
    }
}
