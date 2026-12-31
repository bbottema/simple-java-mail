package org.simplejavamail.providerneutral;

import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.internet.InternetAddress;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.integration.MailJobPreparer;
import org.simplejavamail.api.integration.MailJobProducer;
import org.simplejavamail.api.mailer.spi.DeliveryRecipient;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.AsyncQueueSnapshot;
import org.simplejavamail.api.mailer.MailRecipientDisposition;
import org.simplejavamail.api.mailer.MailRecipientResult;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendConnectionStep;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendMeasurement;
import org.simplejavamail.api.mailer.MailSendResultObserver;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservationBuilder;
import org.simplejavamail.api.mailer.SmtpCapabilities;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.SmtpTlsDetails;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.MailSendSubmissionStep;
import org.simplejavamail.api.mailer.config.Pkcs12Config;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.api.mailer.spi.ContentRequirement;
import org.simplejavamail.api.mailer.spi.DeliveryEnvelope;
import org.simplejavamail.api.mailer.spi.MailTransportAdapter;
import org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter;
import org.simplejavamail.api.mailer.spi.MailTransportResult;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;
import org.simplejavamail.api.outlook.OutlookEmailConversionResult;
import org.simplejavamail.config.ConfigDiagnosticGroup;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.ConfigPropertyDiagnostic;
import org.simplejavamail.converter.EmailConverter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * This little program catches accidental Angus dependencies by exercising Simple Java Mail without Angus and checking that real MIME conversion fails
 * with a helpful missing-provider message instead of a linkage error.
 * <p>
 * Forked JPMS compatibility probe for the packaged {@code org.simplejavamail} module when no Jakarta Mail implementation or registered
 * {@link MailTransportAdapter} is present.
 * <p>
 * During Maven {@code verify}, the {@code verify-provider-neutral-consumers} profile compiles this source separately as
 * {@code org.simplejavamail.providerneutral.consumer} and launches it in a fresh JVM on the module path. That path contains the packaged Simple Java Mail
 * JAR and its provider-neutral dependencies, but deliberately excludes {@code org.simplejavamail.mailprovider.angus} and Angus Mail. The probe verifies
 * that:
 * <ul>
 *     <li>the exported email-building, Java 11 convenience, mail-send-observer, configuration-diagnostic, exact-EML, and transport-SPI types remain readable
 *     without Angus;</li>
 *     <li>a third-party {@link Transport} and {@link MailTransportAdapter} can be implemented from a named module without Angus; and</li>
 *     <li>an operation that really needs a Jakarta Mail implementation fails with an actionable diagnostic.</li>
 * </ul>
 * No message is submitted. {@link FakeTransport} and {@link FakeMailTransportAdapter} are unregistered compile-time probes, not a functioning provider.
 * <p>
 * Keep the assertions aligned with {@code ProviderNeutralClasspathConsumer}, which runs the equivalent probe on the ordinary classpath.
 */
public final class ProviderNeutralConsumer {

	private static void verifyRetryApi() {
		final MailSendRetryPolicy retryPolicy = MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofSeconds(30))
				.withWaitingCapacity(2).withMaximumMessageSize(1024).withMemoryLimit(4096).build();
		if (!retryPolicy.isRetryEnabled() || retryPolicy.getMaximumAttempts() != 3 || retryPolicy.getWaitingCapacity() != 2
				|| retryPolicy.getMaximumMessageSize() != 1024 || retryPolicy.getMemoryLimit() != 4096) {
			throw new AssertionError("Grouped retry policy API");
		}
		if (MailSendRetryPolicy.builder().withWaitingCapacity(2).build().isRetryEnabled()) {
			throw new AssertionError("Resource limits must not enable retries");
		}
	}

	/** Runs all module-path linkage and failure-diagnostic assertions; success is intentionally silent. */
	public static void main(final String[] args) throws Exception {
		verifyRetryApi();
		final Properties configProperties = new Properties();
		configProperties.setProperty(ConfigLoader.Property.DEFAULT_SUBJECT.key(), "provider neutral");
		final SimpleJavaMail simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoader.builder().withProperties(configProperties).load());
		final Email source = simpleJavaMail.emailBuilder().startingBlank()
				.from("sender@example.com")
				.withRecipients(new Recipient(null, "receiver@example.com", Message.RecipientType.TO, null))
				.withPlainText("conversion without a mail provider")
				.withHTMLText("<p>provider-neutral HTML</p>")
				.withAttachment("proof.txt", "provider-neutral attachment".getBytes(StandardCharsets.UTF_8), "text/plain")
				.buildEmailCompletedWithDefaultsAndOverrides();
		assertMailSendObserverApiIsAvailable(simpleJavaMail);
		assertMailSendDiagnosticsInspectionApiIsAvailable();
		assertLegacyContentSupportApiIsAvailable(simpleJavaMail);
		assertSendingLimitsApiIsAvailable(simpleJavaMail);
		assertAsyncQueueApiIsAvailable(simpleJavaMail);
		assertExecutionControlApiIsAvailable(simpleJavaMail, source);
		assertUnknownTransportFailureApiIsAvailable();
		assertRecipientReplyApiIsAvailable();
		assertConnectionProbeApiIsAvailable();
		assertExecutionViewsApiIsAvailable();
		assertConnectionFailoverApiIsAvailable(simpleJavaMail);
		assertEnvelopeIdentifierApiIsAvailable(simpleJavaMail);
		assertRecipientRejectionApiIsAvailable(simpleJavaMail);
		assertSigningTemplateApiIsAvailable(simpleJavaMail);
		assertRecipientDsnApiIsAvailable(simpleJavaMail);
		assertConfigDiagnosticsApiIsAvailable(simpleJavaMail);
		assertLockedConfigurationApiIsAvailable();
		assertExactEmailApiIsAvailable(simpleJavaMail);
		assertMailIntegrationIsAvailable(simpleJavaMail, source);
		assertJava11ConvenienceApiIsAvailable(simpleJavaMail, source);
		assertAngusIsAbsent();
		assertMissingImplementationFailsClearly(source);
	}

	private static void assertMailIntegrationIsAvailable(final SimpleJavaMail factory, final Email source) {
		final MailIntegration integration = factory.integration();
		final MailJobPreparer<Email> preparer = integration.preparer(Function.identity());
		if (preparer.prepare(source) != source) {
			throw new AssertionError("A preparer must work without a mail provider");
		}
		final MailJobProducer<Email> producer = integration.producer(Function.identity());
		if (producer.enqueue(source) != source) {
			throw new AssertionError("The producer must pass the application payload through without a transport provider");
		}
	}

	/** Applications read completed reports; their construction belongs to the library. */
	@SuppressWarnings("unused")
	private static void assertMailSendDiagnosticsInspectionApiIsAvailable() {
		final Function<MailSendDiagnostics, Duration> elapsed = MailSendDiagnostics::getElapsed;
		final Function<MailSendDiagnostics, MailSendMeasurement> retryWait = MailSendDiagnostics::getRetryWait;
		final Function<MailSendDiagnostics, List<MailSendSubmissionStep>> submissions = MailSendDiagnostics::getSubmissionHistory;
		final Function<MailSendSubmissionStep, Integer> replyCode = MailSendSubmissionStep::getSmtpReplyCode;
	}

	/** A failover policy and its connection history remain usable before a Jakarta Mail implementation is installed. */
	private static void assertConnectionFailoverApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofSeconds(30)).build();
		simpleJavaMail.mailerBuilder().clearFailoverMailer();
		if (policy.getPrimaryConnectionAttempts() != 1) {
			throw new AssertionError("Failover defaults or clearing are unavailable");
		}
		@SuppressWarnings("unused") final BiFunction<Mailer, FailoverPolicy, ?> configuredFailoverRoute =
				(destination, selectedPolicy) -> simpleJavaMail.mailerBuilder().withFailoverMailer(destination, selectedPolicy);
		@SuppressWarnings("unused") final java.util.function.Predicate<MailSendOutcome> confirmed =
				MailSendOutcome::isSuccessfulAndFullyAccepted;
		@SuppressWarnings("unused") final Function<MailSendOutcome, AsyncQueueRejectionReason> admissionRefusal =
				MailSendOutcome::getAdmissionRejectionReason;
		@SuppressWarnings("unused") final Function<MailSendOutcome, List<MailSendConnectionStep>> connectionHistory =
				outcome -> outcome.getDiagnostics().orElseThrow().getConnectionHistory();
	}

	private static void assertLockedConfigurationApiIsAvailable() {
		final SimpleJavaMail factory = SimpleJavaMail.withConfig(ConfigLoader.builder()
				.withMap(Map.of("simplejavamail.locked.defaults.subject", "Company mail")).load());
		if (!"Company mail".equals(factory.emailBuilder().startingBlank().withTemplateOptions(EmailTemplateOptions.builder().ignoringDefaults().build()).buildEmailCompletedWithDefaultsAndOverrides().getSubject())) {
			throw new AssertionError("Message locks need no transport provider");
		}
	}

	/** Rate configuration and diagnostics need no provider implementation. */
	private static void assertSendingLimitsApiIsAvailable(final SimpleJavaMail factory) {
		final SendingRateLimit rule = factory.mailerBuilder().withSendingLimitsConfig(SendingLimitsConfig.builder().withMessageRateLimit(30, Duration.ofMinutes(1)).withRecipientRateLimit(100, Duration.ofMinutes(1)).withRateLimitGroup("account").withRateLimitBurstsAllowed(false).build())
				.getSendingLimitsConfig().getMessageRateLimit();
		if (rule.getCount() != 30 || !rule.getPeriod().equals(Duration.ofMinutes(1))) {
			throw new AssertionError("Sending-limit API is unavailable");
		}
		if (factory.mailerBuilder().withSendingLimitsConfig(SendingLimitsConfig.builder().clearMessageRateLimit().clearRecipientRateLimit().clearRateLimitGroup().resetRateLimitBurstsAllowed().build())
				.getSendingLimitsConfig().getRecipientRateLimit() != null) {
			throw new AssertionError("Reset created an implicit sending limit");
		}
		@SuppressWarnings("unused") final Function<Mailer, SendingRateLimit> configured = mailer -> mailer.getOperationalConfig().getMessageRateLimit();
	}

	/** Server compatibility permission must be usable without depending on the bundled provider. */
	private static void assertLegacyContentSupportApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		if (!simpleJavaMail.mailerBuilder().withConnectionConfig(ConnectionConfig.builder().withLegacySmtpContentSupport(true).build()).getConnectionConfig().getLegacySmtpContentSupport()) {
			throw new AssertionError("Legacy SMTP content support was not retained by the builder");
		}
		@SuppressWarnings("unused") final Function<Mailer, Boolean> configured = mailer -> mailer.getOperationalConfig().isLegacySmtpContentSupportEnabled();
		@SuppressWarnings("unused") final Function<PreparedMail, Boolean> selected = PreparedMail::isLegacySmtpContentSupportEnabled;
	}

	/** Recipient policies and their ordered SPI representation must not load Angus. */
	private static void assertRecipientDsnApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final Recipient recipient = simpleJavaMail.recipientBuilder().withAddress("recipient@example.org").withType(Message.RecipientType.TO)
				.withDeliveryStatusNotificationNotifyOptions(DeliveryStatusNotification.NotifyOption.NEVER).build();
		final Email email = simpleJavaMail.emailBuilder().startingBlank()
				.withRecipients(simpleJavaMail.recipientsBuilder().withDefaultDeliveryStatusNotificationNotifyOptions(DeliveryStatusNotification.NotifyOption.FAILURE)
						.withRecipient(recipient).buildRecipients()).buildEmail();
		final DeliveryEnvelope envelope = DeliveryEnvelope.builder()
			.withRecipientOptions(List.of(new DeliveryRecipient(recipient.getAddress(), recipient.getDeliveryStatusNotificationNotifyOptions())))
			.build();
		if (!email.getRecipients().get(0).equals(recipient) || !envelope.hasRecipientNotifyOptions()
				|| !envelope.getRecipientOptions().get(0).getNotifyOptions().contains(DeliveryStatusNotification.NotifyOption.NEVER)) {
			throw new AssertionError("Provider-neutral recipient NOTIFY preferences are unavailable");
		}
		@SuppressWarnings("unused") final BiFunction<ExactEmailBuilder, Recipient[], ExactEmailBuilder> exactRecipients =
				ExactEmailBuilder::withEnvelopeRecipients;
		final SmtpDeliveryEnvelope saved = SmtpDeliveryEnvelope.builder().withRecipients(List.of(recipient)).build();
		if (!saved.getRecipients().get(0).getDeliveryStatusNotificationNotifyOptions().equals(recipient.getDeliveryStatusNotificationNotifyOptions())) {
			throw new AssertionError("The stored envelope lost a recipient preference");
		}
		@SuppressWarnings("unused") final BiFunction<ExactEmailBuilder, SmtpDeliveryEnvelope, ExactEmailBuilder> restore =
				ExactEmailBuilder::withDeliveryEnvelope;
		@SuppressWarnings("unused") final BiFunction<SmtpDeliveryOptions.Builder, DeliveryStatusNotification.NotifyOption[], SmtpDeliveryOptions.Builder> notificationOptions =
				SmtpDeliveryOptions.Builder::withDeliveryStatusNotificationNotifyOptions;
		@SuppressWarnings("unused") final BiFunction<SmtpDeliveryOptions.Builder, DeliveryStatusNotification.ReturnOption, SmtpDeliveryOptions.Builder> returnOption =
				SmtpDeliveryOptions.Builder::withDeliveryStatusNotificationReturnOption;
		@SuppressWarnings("unused") final BiFunction<ExactEmailBuilder, SmtpDeliveryOptions, ExactEmailBuilder> exactOptions =
				ExactEmailBuilder::withSmtpDeliveryOptions;
	}

	/** Constructing and sharing signing policy must not load a signing module or SMTP provider. */
	private static void assertSigningTemplateApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final DkimConfig signing = DkimConfig.builder().dkimPrivateKeyData("key").dkimSigningDomain("example.org").dkimSelector("selector").build();
		final Email template = simpleJavaMail.emailBuilder().startingBlank().signWithDomainKey(signing).buildEmail();
		final Email configuredTemplate = simpleJavaMail.mailerBuilder().withEmailDefaults(template).getEmailDefaults();
		if (configuredTemplate != template || template.getFromRecipient() != null || template.getDkimConfig() != signing) {
			throw new AssertionError("Provider-neutral signing templates are unavailable");
		}
	}

	/** SMTP envelope requirements remain ordinary immutable Email data even when no SMTP implementation is installed. */
	private static void assertEnvelopeIdentifierApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final DeliveryStatusNotification notification = DeliveryStatusNotification.builder().envelopeId("consumer+42").build();
		final Email email = simpleJavaMail.emailBuilder().startingBlank().withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withDeliveryStatusNotification(notification).withDeliveryStatusNotificationReturnOption(DeliveryStatusNotification.ReturnOption.HEADERS_ONLY).withTlsRequiredForOnwardDelivery().build()).buildEmail();
		if (!"consumer+42".equals(email.getDeliveryStatusNotification().getEnvelopeId()) || email.isDeliveryStatusNotificationRequired()
				|| !notification.equals(notification.toBuilder().build()) || !email.isTlsRequiredForOnwardDelivery()) {
			throw new AssertionError("Provider-neutral SMTP envelope model is unavailable");
		}
		@SuppressWarnings("unused") final BiFunction<SmtpDeliveryOptions.Builder, String, SmtpDeliveryOptions.Builder> identifier =
				SmtpDeliveryOptions.Builder::fixingEnvelopeId;
		@SuppressWarnings("unused") final Function<SmtpDeliveryOptions.Builder, SmtpDeliveryOptions.Builder> requireTls =
				SmtpDeliveryOptions.Builder::withTlsRequiredForOnwardDelivery;
		@SuppressWarnings("unused") final Function<MailSubmissionReceipt, String> effectiveEnvelopeId = MailSubmissionReceipt::getEnvelopeId;
		@SuppressWarnings("unused") final Function<MailSubmissionReceipt, Boolean> requireTlsUsed = MailSubmissionReceipt::isRequireTlsUsed;
		@SuppressWarnings("unused") final BiFunction<MailTransportResult, String, MailTransportResult> reportedEnvelopeId = MailTransportResult::withEnvelopeId;
		@SuppressWarnings("unused") final BiFunction<MailTransportAdapter, DeliveryEnvelope, Boolean> envelopeSupport =
				MailTransportAdapter::supportsDeliveryEnvelope;
	}

	/** Recipient-rejection choices remain nullable Email data, not provider-specific types or Session properties. */
	private static void assertRecipientRejectionApiIsAvailable(final SimpleJavaMail mail) {
		final EmailPopulatingBuilder builder = mail.emailBuilder().startingBlank().withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(false).build());
		if (!Boolean.FALSE.equals(builder.getSmtpDeliveryOptions().getSendingToAcceptedRecipients())
				|| !Boolean.FALSE.equals(builder.buildEmail().getSendingToAcceptedRecipients())
				|| builder.withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder().clearSendingToAcceptedRecipients().build()).buildEmail().getSendingToAcceptedRecipients() != null) {
			throw new AssertionError("Provider-neutral recipient-rejection choice is unavailable");
		}
		@SuppressWarnings("unused") final BiFunction<SmtpDeliveryOptions.Builder, Boolean, SmtpDeliveryOptions.Builder> choice =
				SmtpDeliveryOptions.Builder::withSendingToAcceptedRecipients;
		@SuppressWarnings("unused") final Function<SmtpDeliveryOptions.Builder, SmtpDeliveryOptions.Builder> clearChoice = SmtpDeliveryOptions.Builder::clearSendingToAcceptedRecipients;
		@SuppressWarnings("unused") final Function<SmtpDeliveryOptions, Boolean> getChoice = SmtpDeliveryOptions::getSendingToAcceptedRecipients;
		@SuppressWarnings("unused") final Function<ExactEmailBuilder, SmtpDeliveryOptions> getExactOptions = ExactEmailBuilder::getSmtpDeliveryOptions;
		@SuppressWarnings("unused") final Function<ExactEmailBuilder, ExactEmailBuilder> restoreExactOptions = ExactEmailBuilder::useConfiguredSmtpDeliveryOptions;
		final DeliveryEnvelope envelope = DeliveryEnvelope.builder()
			.withRecipientOptions(List.of())
			.withSendingToAcceptedRecipients(false)
			.build();
		if (!Boolean.FALSE.equals(envelope.getSendingToAcceptedRecipients()) || !envelope.hasProviderSpecificOptions()
				|| new FakeMailTransportAdapter().supportsSendingToAcceptedRecipients()) {
			throw new AssertionError("Envelope requirement or backwards-compatible provider opt-in is unavailable");
		}
	}

	/** Both views and receipt-bearing sends must compile without pulling provider types into the public API. */
	private static void assertExecutionViewsApiIsAvailable() {
		@SuppressWarnings("unused") final Function<Mailer, Mailer.Sync> sync = Mailer::sync;
		@SuppressWarnings("unused") final Function<Mailer, Mailer.Async> async = Mailer::async;
		@SuppressWarnings("unused") final BiConsumer<Mailer.Sync, Email> ignoreReceipt = Mailer.Sync::sendMail;
		@SuppressWarnings("unused") final BiFunction<Mailer.Sync, Email, MailSubmissionReceipt> receipt = Mailer.Sync::sendMail;
		@SuppressWarnings("unused") final BiFunction<Mailer.Async, Email, MailSend<MailSubmissionReceipt>> send = Mailer.Async::sendMail;
		@SuppressWarnings("unused") final BiConsumer<Mailer.Sync, Iterable<Email>> batch = Mailer.Sync::sendMailsInSimpleBatch;
		@SuppressWarnings("unused") final BiFunction<Mailer.Async, Iterable<Email>, MailSend<Void>> asyncBatch = Mailer.Async::sendMailsInSimpleBatch;
		@SuppressWarnings("unused") final Consumer<Mailer.Sync> connectionTest = Mailer.Sync::testConnection;
		@SuppressWarnings("unused") final Function<Mailer.Async, CompletableFuture<Void>> asyncTest = Mailer.Async::testConnection;
	}

	/** The connection report and its optional adapter must link without Angus, including all four Mailer entry points. */
	private static void assertConnectionProbeApiIsAvailable() {
		@SuppressWarnings("unused") final Function<Mailer.Sync, SmtpConnectionReport> probe = view -> view.probe().connection();
		@SuppressWarnings("unused") final BiFunction<Mailer.Sync, Boolean, SmtpConnectionReport> authenticatedProbe = (view, auth) -> (auth ? view.probe().withAuthentication() : view.probe()).connection();
		@SuppressWarnings("unused") final Function<Mailer.Async, CompletableFuture<SmtpConnectionReport>> asyncProbe = view -> view.probe().connection();
		@SuppressWarnings("unused") final BiFunction<Mailer.Async, Boolean, CompletableFuture<SmtpConnectionReport>> asyncAuthProbe = (view, auth) -> (auth ? view.probe().withAuthentication() : view.probe()).connection();
		@SuppressWarnings("unused") final Function<SmtpConnectionProbeAdapter, Class<?>> adapterType = Object::getClass;
		final SmtpConnectionReport report = SmtpConnectionReport.builder().host("localhost").port(25).protocol("smtp")
				.startedAt(Instant.EPOCH).completedAt(Instant.EPOCH).supported(true).connected(true).tlsActive(true)
				.afterTls(new SmtpCapabilities(Map.of("DSN", List.of(""), "SIZE", List.of("100"))))
				.tlsDetails(new SmtpTlsDetails("TLSv1.3", "example", List.of("CN=localhost"), true, null)).warnings(List.of()).build();
		if (!report.isSuccessful() || !report.getEffectiveCapabilities().orElseThrow().supports("DSN")
				|| report.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize() != 100) {
			throw new AssertionError("SMTP connection probe API is unavailable");
		}
	}

	/** Verifies the factory snapshot and grouped diagnostic API can be linked through the exported config package. */
	private static void assertConfigDiagnosticsApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final ConfigPropertyDiagnostic subjectDiagnostic = simpleJavaMail.getConfig()
				.getDiagnostics()
				.getProperties(ConfigDiagnosticGroup.EMAIL_DEFAULTS)
				.get(0);
		if (!ConfigLoader.Property.DEFAULT_SUBJECT.key().equals(subjectDiagnostic.getPropertyName())
				|| subjectDiagnostic.isRedacted()) {
			throw new AssertionError("Configuration diagnostics API is unavailable");
		}
	}

	/** Queue configuration and diagnostics must not depend on an SMTP implementation. */
	private static void assertAsyncQueueApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		if (simpleJavaMail.mailerBuilder().withAsyncExecutionConfig(AsyncExecutionConfig.builder().withQueueCapacity(4).waitForCapacity(Duration.ofMillis(250)).build())
				.getAsyncExecutionConfig().getQueueCapacity() != 4) {
			throw new AssertionError("Async queue configuration API is unavailable");
		}
		// Compile the optional return type without constructing a Mailer, which would need a Jakarta Mail implementation here.
		@SuppressWarnings("unused") final Function<Mailer, Optional<AsyncQueueSnapshot>> inspection = Mailer::getAsyncQueueSnapshot;
		@SuppressWarnings("unused") final Function<AsyncQueueSnapshot, Integer> pending = AsyncQueueSnapshot::getPendingCompletionCount;
		@SuppressWarnings("unused") final Function<CapacityRegistration, CompletableFuture<Void>> close = CapacityRegistration::closeAsync;
		@SuppressWarnings("unused") final Function<Mailer, CapacityListenerBuilder> listener = mailer -> mailer.capacity().listener()
				.onAdmissionGranted(place -> PullResult.WAIT_FOR_WORK)
				.onAdmissionGrantedWhenPoolHasRoom(place -> PullResult.WAIT_FOR_WORK).withParallelism(2);
		@SuppressWarnings("unused") final Function<CapacityListenerBuilder, org.simplejavamail.api.mailer.CapacityRegistration> paused =
				CapacityListenerBuilder::registerPaused;
		@SuppressWarnings("unused") final java.util.function.BiFunction<Email, jakarta.mail.internet.MimeMessage,
				org.simplejavamail.api.email.SmtpDeliveryEnvelope> envelope = simpleJavaMail.integration()::resolveDeliveryEnvelope;
		@SuppressWarnings("unused") final Function<Mailer.Async, SendReservationBuilder> reservation = Mailer.Async::sendReservation;
		@SuppressWarnings("unused") final Function<SendReservationBuilder, Optional<org.simplejavamail.api.mailer.SendReservation>> pooled =
				SendReservationBuilder::reserveIfPoolHasRoom;
		if (new MailSendRejectedException(AsyncQueueRejectionReason.QUEUE_FULL).getReason() != AsyncQueueRejectionReason.QUEUE_FULL) {
			throw new AssertionError("Async queue diagnostics API is unavailable");
		}
	}

	/** Completion views and optional control must link without a provider implementation. */
	private static void assertExecutionControlApiIsAvailable(final SimpleJavaMail mail, final Email email) {
		final CompletableFuture<Void> producer = new CompletableFuture<>();
		final AtomicInteger requests = new AtomicInteger();
		final MailSend<Void> send = new MailSend<>(producer, requests::incrementAndGet);
		send.getCompletion().cancel(true);
		send.requestCancellation();
		send.requestCancellation();
		producer.complete(null);
		if (requests.get() != 1 || !send.getCompletion().isDone() || send.getCompletion().isCancelled()) {
			throw new AssertionError("Completion views affected the operation");
		}
		if (mail.mailerBuilder().withMailSendTimeout(Duration.ofSeconds(1))
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> { }, Runnable::run).build()).getMailSendTimeout() == null
				|| new MailSendCancelledException(null, null).getSubmissionReceipt().isPresent()
				|| new MailSendTimeoutException(null, null).getSubmissionReceipt().isPresent()) {
			throw new AssertionError("Execution control API is unavailable");
		}
		@SuppressWarnings("unused") final Function<Mailer, MailSend<MailSubmissionReceipt>> start = mailer -> mailer.async().sendMail(email);
		@SuppressWarnings("unused") final BiFunction<MailTransportLifecycleAdapter, Transport, Optional<Runnable>> abort =
				MailTransportLifecycleAdapter::createAbortAction;
	}

	private static void assertAngusIsAbsent() {
		try {
			Class.forName("org.eclipse.angus.mail.smtp.SMTPTransport");
			throw new AssertionError("Angus unexpectedly appeared on the provider-neutral module path");
		} catch (ClassNotFoundException expected) {
			// expected: this runtime path intentionally contains no Jakarta Mail implementation
		}
	}

	/**
	 * Verifies the exact-EML entry point and preservation enum are present without invoking parsing, which intentionally needs a mail implementation.
	 */
	private static void assertExactEmailApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final Function<byte[], ExactEmailBuilder> exactStarter =
				simpleJavaMail.emailBuilder()::startingFromExactEml;
		if (exactStarter == null || ContentRequirement.valueOf("PRESERVE_ALL_BYTES") != ContentRequirement.PRESERVE_ALL_BYTES) {
			throw new AssertionError("Exact EML API is unavailable");
		}
	}

	/** Verifies that the Java 11 Path and Instant conveniences link without opening files or invoking a mail provider. */
	private static void assertJava11ConvenienceApiIsAvailable(final SimpleJavaMail simpleJavaMail, final Email source) {
		final Function<Path, ConfigLoader> pathConfigSource = ConfigLoader.builder()::withPropertiesFile;
		final Function<Path, ExactEmailBuilder> exactPathStarter = simpleJavaMail.emailBuilder()::startingFromExactEml;
		final EmailPopulatingBuilder builder = simpleJavaMail.emailBuilder().startingBlank();
		final Function<Path, EmailPopulatingBuilder> bodyPathReader = builder::withPlainText;
		final Function<Instant, EmailPopulatingBuilder> sentDateFixer = builder::fixingSentDate;
		final Function<Path, DkimConfig.DkimConfigBuilder> dkimPathReader = DkimConfig.builder()::dkimPrivateKeyPath;
		final Function<Path, Pkcs12Config.Pkcs12ConfigBuilder> pkcs12PathReader = Pkcs12Config.builder()::pkcs12Store;
		final Function<Path, SmimeEncryptionConfig.SmimeEncryptionConfigBuilder> certificatePathReader =
				SmimeEncryptionConfig.builder()::x509Certificate;
		final Function<Path, SmimeSigningConfig.SmimeSigningConfigBuilder> signingStorePathReader = path ->
				SmimeSigningConfig.builder().pkcs12Config(path, "password", "alias", "password");
		final Function<Path, Email> emlPathReader = EmailConverter::emlToEmail;
		final Function<Path, OutlookEmailConversionResult> outlookPathReader = EmailConverter::outlookMsgToEmailBuilderWithOutlookData;

		if (pathConfigSource == null || exactPathStarter == null || bodyPathReader == null || sentDateFixer == null
				|| dkimPathReader == null || pkcs12PathReader == null || certificatePathReader == null || emlPathReader == null
				|| signingStorePathReader == null || outlookPathReader == null || source.getSentDateAsInstant() != null) {
			throw new AssertionError("Java 11 convenience API is unavailable");
		}
	}

	/** Verifies the complete observer API can be linked and configured without constructing a transport or sending an email. */
	private static void assertMailSendObserverApiIsAvailable(final SimpleJavaMail simpleJavaMail) {
		final MailSendResultObserver observer = outcome -> {
			outcome.getObservationId();
			outcome.getInitialMessageId();
			outcome.getEffectiveMessageId();
			outcome.getRequestedAt();
			outcome.getReadyAt();
			outcome.getStartedAt();
			outcome.getCompletedAt();
			outcome.isSuccessful();
			outcome.isLoggingOnly();
			outcome.getSubmissionReceipt();
			outcome.getFailure();
			outcome.getDiagnostics().ifPresent(report -> {
				report.getElapsed();
				report.getPreparation().getElapsed();
				report.getScheduling().getUnavailableReason();
				report.getRateLimitWait().getElapsed();
				report.getConnectionAcquisition().getElapsed();
				report.getMimePreparation().getElapsed();
				report.getSubmission().isFailureObservedHere();
				report.getCleanup().getElapsed();
				report.getSmtpHost();
				report.getSmtpPort();
			});
		};
		simpleJavaMail.mailerBuilder()
				.withSMTPServer("localhost", 25)
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(observer).withProgressObserver(progress -> {
					progress.getObservationId();
					progress.getSequence();
					progress.getObservedAt();
					progress.getElapsed();
					progress.getStage();
					progress.getSubmissionAttempt();
					progress.getInitialMessageId();
					progress.getEffectiveMessageId();
					progress.getBytesWritten();
					progress.getTotalBytes();
				}, Runnable::run).build());
	}

	/** Verifies that third-party adapters can report a failed submission whose final acceptance remains unknown. */
	private static void assertUnknownTransportFailureApiIsAvailable() {
		final MessagingException failure = new MessagingException("final response unavailable");
		final MailTransportResult result = MailTransportResult.failedWithUnknownAcceptance(failure, null, null);
		if (result.getStatus() != MailSubmissionStatus.UNKNOWN || result.getFailure().orElse(null) != failure) {
			throw new AssertionError("Unknown transport-failure API is unavailable");
		}
	}

	/** Exercises structured recipient results and retry guidance without linking an SMTP implementation. */
	private static void assertRecipientReplyApiIsAvailable() throws Exception {
		final MailRecipientResult recipient = new MailRecipientResult("recipient@example.org", "recipient@example.org",
				MailRecipientDisposition.VALID_UNSENT, true, new SmtpServerResponse(450, "450 4.2.0 busy"));
		final MailTransportResult result = MailTransportResult.failed(new MessagingException("rejected"), null,
				null, new Address[]{new InternetAddress("recipient@example.org")}, null)
				.withRecipientResults(List.of(recipient), MailRetryDisposition.SAFE_TO_RETRY_ALL).withMessageSizeFacts(1234L, 5000L);
		if (!Long.valueOf(1234).equals(result.getMessageSize()) || !Long.valueOf(5000).equals(result.getServerMaximumMessageSize())) {
			throw new AssertionError("Submission size facts are unavailable");
		}
		if (result.getRecipientResults().get(0).getRcptStatus() != SmtpRecipientStatus.TEMPORARILY_REJECTED
				|| !Boolean.TRUE.equals(recipient.getRcptAttempted())
				|| !recipient.getRcptResponse().orElseThrow().getEnhancedStatusCode().orElseThrow().isTemporaryFailure()
				|| !"4.2.0".equals(recipient.getRcptResponse().orElseThrow().getEnhancedStatusCode().orElseThrow().toString())) {
			throw new AssertionError("Recipient reply API is unavailable");
		}
	}

	private static void assertMissingImplementationFailsClearly(final Email email) {
		try {
			EmailConverter.emailToMimeMessage(email);
			throw new AssertionError("Conversion unexpectedly worked without a Jakarta Mail implementation");
		} catch (IllegalStateException expected) {
			if (!expected.getMessage().contains("needs a Jakarta Mail implementation")) {
				throw new AssertionError("Missing implementation error was not actionable", expected);
			}
		}
	}

	/**
	 * Minimal third-party adapter implementation used only to prove the SPI has no Angus linkage. It is deliberately absent from service registration.
	 */
	public static final class FakeMailTransportAdapter implements MailTransportAdapter {
		@Override
		public boolean supports(final Transport transport) {
			return transport instanceof FakeTransport;
		}

		@Override
		public MailTransportResult sendMessage(final Transport transport, final PreparedMail preparedMail) {
			return MailTransportResult.unknown(null);
		}
	}

	/** Minimal provider-owned transport type recognized by {@link FakeMailTransportAdapter}; it is never registered, connected, or used by this probe. */
	public static final class FakeTransport extends Transport {
		private static Message sentMessage;

		public FakeTransport(final Session session, final URLName urlName) {
			super(session, urlName);
		}

		@Override
		protected boolean protocolConnect(final String host, final int port, final String user, final String password) {
			return true;
		}

		@Override
		public void sendMessage(final Message message, final Address[] addresses) {
			sentMessage = message;
		}
	}
}
