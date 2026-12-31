package org.simplejavamail.mailer.internal;

import org.simplejavamail.config.ConfigKeys;

import static org.simplejavamail.internal.config.ConfigurationSnapshot.locksOf;

import com.sanctionco.jmail.EmailValidator;
import jakarta.mail.internet.MimeMessage;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.ToString;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.internal.clisupport.CliEmailRecipientBuilder;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.config.Pkcs12Config;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.ConfigLoader.Property;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.email.internal.EmailStartingBuilderImpl;
import org.simplejavamail.email.internal.ConfidentialContentState;
import org.simplejavamail.email.internal.GovernedEmailInspection;
import org.simplejavamail.email.internal.EmailConfigurationResolver.CollectionOccurrence;
import org.simplejavamail.email.internal.EmailConfigurationResolver.CollectionSelection;
import org.simplejavamail.email.internal.EmailConfigurationResolver;
import org.simplejavamail.email.internal.InternalEmail;
import org.simplejavamail.email.internal.InternalEmailPopulatingBuilder;
import org.simplejavamail.email.internal.SubmissionRestrictions;
import org.simplejavamail.api.email.EmailProperty;
import org.simplejavamail.internal.configresolution.ConfigurationResolution;
import org.simplejavamail.internal.configresolution.ConfigurationOrigin;
import org.simplejavamail.internal.email.HeaderSettings;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.Objects;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static java.lang.Boolean.TRUE;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_BCC_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_BCC_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_BOUNCETO_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_BOUNCETO_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CALENDAR_TEXT_CONTENT_TRANSFER_ENCODING;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CC_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CC_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CONTENT_TRANSFER_ENCODING;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_DELIVERY_STATUS_NOTIFICATION_NOTIFY;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_DELIVERY_STATUS_NOTIFICATION_RETURN_OPTION;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_REQUIRE_TLS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_SEND_TO_ACCEPTED_RECIPIENTS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_FROM_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_FROM_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_HTML_TEXT_CONTENT_TRANSFER_ENCODING;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_PLAIN_TEXT_CONTENT_TRANSFER_ENCODING;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_REPLYTO_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_REPLYTO_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_SUBJECT;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_TO_ADDRESS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_TO_NAME;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_EXCLUDED_HEADERS_FROM_DEFAULT_SIGNING_LIST;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_PRIVATE_KEY_FILE_OR_DATA;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SELECTOR;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SIGNING_ALGORITHM;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SIGNING_BODY_CANONICALIZATION;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SIGNING_DOMAIN;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SIGNING_HEADER_CANONICALIZATION;
import static org.simplejavamail.config.ConfigLoader.Property.DKIM_SIGNING_USE_LENGTH_PARAM;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_ENCRYPTION_CERTIFICATE;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_ENCRYPTION_CIPHER;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_ENCRYPTION_KEY_ENCAPSULATION_ALGORITHM;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_ALGORITHM;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_KEYSTORE;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_KEYSTORE_PASSWORD;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_KEY_ALIAS;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_KEY_PASSWORD;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;
import static org.simplejavamail.internal.util.Preconditions.verifyNonnullOrEmpty;

/**
 * Governance for all emails being sent through the current {@link org.simplejavamail.api.mailer.Mailer} instance. That is, this class represents actions
 * taken or configuration used by default for each individual email sent through the current mailer. For example, you might want to S/MIME sign all emails
 * by default. You <em>can</em> do it manually on each email of course, but then the keystore used for this is not reused.
 * <p>
 * Also, you can supply a custom {@link Email email} instance which will be used for defaults or overrides. For example,
 * you can set a default from address or subject. Any fields that are not set on the email will be taken from the defaults (properties). Any fields that are set on the
 * email will be used instead of the defaults.
 */
@ToString
@Getter
public class EmailGovernanceImpl implements EmailGovernance {

	private static final SimpleJavaMailConfig EMPTY_CONFIG = ConfigLoader.builder().load();

	@Getter(AccessLevel.NONE)
	@NotNull private final SimpleJavaMailConfig config;
	@Getter(AccessLevel.NONE)
	@NotNull private final EmailStartingBuilder emailBuilder;
	@Getter(AccessLevel.NONE)
	@ToString.Exclude
	private final LockedEmailConfiguration lockedEmailConfiguration;

	// for internal convenience in junit tests
	public static EmailGovernance NO_GOVERNANCE() {
		return new EmailGovernanceImpl(EMPTY_CONFIG, new EmailStartingBuilderImpl(EMPTY_CONFIG), null, null, null, null);
	}

	/**
	 * Internal factory for completion routes that apply the snapshot captured by an email builder.
	 *
	 * @see org.simplejavamail.api.email.EmailPopulatingBuilder#buildEmailCompletedWithDefaultsAndOverrides()
	 */
	public static EmailGovernance withConfig(@NotNull final SimpleJavaMailConfig config) {
		return new EmailGovernanceImpl(config, new EmailStartingBuilderImpl(config), null, null, null, null);
	}

	/**
	 * The effective email validator used for email validation. Can be <code>null</code> if no validation should be done.
	 * @see MailerGenericBuilder#withEmailValidator(EmailValidator)
	 * @see EmailValidator
	 */
	@Nullable private final EmailValidator emailValidator;

	/**
	 * Supplied defaults template, or the snapshot-derived template when none was supplied.
	 * @see MailerGenericBuilder#withEmailDefaults(Email)
	 */
	@Getter(AccessLevel.NONE)
	@NotNull private final Email emailDefaults;

	/**
	 * Supplied overrides template, or an empty template when none was supplied.
	 * @see MailerGenericBuilder#withEmailOverrides(Email)
	 */
	@Getter(AccessLevel.NONE)
	@NotNull private final Email emailOverrides;

	/**
	 * Determines at what size Simple Java Mail should reject a MimeMessage. Useful if you know your SMTP server has a limit.
	 * @see MailerGenericBuilder#withMaximumEmailSize(int)
	 */
	@Nullable private final Integer maximumEmailSize;

	public EmailGovernanceImpl(@Nullable EmailValidator emailValidator, @Nullable Email emailDefaults, @Nullable Email emailOverrides, @Nullable Integer maximumEmailSize) {
		this(EMPTY_CONFIG, new EmailStartingBuilderImpl(EMPTY_CONFIG), emailValidator, emailDefaults, emailOverrides, maximumEmailSize);
	}

	EmailGovernanceImpl(@NotNull final SimpleJavaMailConfig config,
			@NotNull final EmailStartingBuilder emailBuilder,
			@Nullable final EmailValidator emailValidator,
			@Nullable final Email emailDefaults,
			@Nullable final Email emailOverrides,
			@Nullable final Integer maximumEmailSize) {
		this.config = requireNonNull(config, "config");
		this.emailBuilder = requireNonNull(emailBuilder, "emailBuilder");
		this.emailValidator = emailValidator;
		// A replacement template skips ordinary property defaults, including their key-file reads. Only locked requirements remain applicable.
		final Email configuredDefaults = emailDefaults == null ? createConfiguredDefaults(property -> config.asMap().containsKey(property))
				: locksOf(config).isEmpty() ? emailDefaults : createConfiguredDefaults(locksOf(config)::contains);
		this.emailDefaults = EmailConfigurationResolver.template(emailDefaults, emailDefaults == null ? configuredDefaults : null,
				true, "withEmailDefaults");
		final Email emptyOverrides = emailOverrides == null ? emailBuilder.startingBlank().buildEmail() : null;
		this.emailOverrides = EmailConfigurationResolver.template(emailOverrides, emptyOverrides, false, "withEmailOverrides");
		this.maximumEmailSize = maximumEmailSize;
		this.lockedEmailConfiguration = new LockedEmailConfiguration(config, configuredDefaults);
	}

	// FIXME default notificationTo is missing
	private Email createConfiguredDefaults(final Predicate<Property> includeProperty) {
		final EmailPopulatingBuilder allDefaults = emailBuilder.startingBlank();
		final CliEmailRecipientBuilder recipientDefaults = (CliEmailRecipientBuilder) allDefaults;

		if (includeProperty.test(DEFAULT_FROM_ADDRESS)) {
			allDefaults.from(config.get(ConfigKeys.DEFAULT_FROM_NAME), verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_FROM_ADDRESS)));
		}
		if (includeProperty.test(DEFAULT_REPLYTO_ADDRESS)) {
			allDefaults.withReplyTo(config.get(ConfigKeys.DEFAULT_REPLYTO_NAME), verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_REPLYTO_ADDRESS)));
		}
		if (includeProperty.test(DEFAULT_BOUNCETO_ADDRESS)) {
			allDefaults.withBounceTo(config.get(ConfigKeys.DEFAULT_BOUNCETO_NAME), verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_BOUNCETO_ADDRESS)));
		}
		if (includeProperty.test(DEFAULT_DELIVERY_STATUS_NOTIFICATION_NOTIFY)) {
			((InternalEmailPopulatingBuilder) allDefaults).withDeliveryStatusNotificationNotifyOptions(DeliveryStatusNotification.parseNotifyOptions(
					verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_DELIVERY_STATUS_NOTIFICATION_NOTIFY))).toArray(new DeliveryStatusNotification.NotifyOption[0]));
		}
		if (includeProperty.test(DEFAULT_DELIVERY_STATUS_NOTIFICATION_RETURN_OPTION)) {
			((InternalEmailPopulatingBuilder) allDefaults).withDeliveryStatusNotificationReturnOption(verifyNonnullOrEmpty(
					config.get(ConfigKeys.DEFAULT_DELIVERY_STATUS_NOTIFICATION_RETURN_OPTION)));
		}
		if (includeProperty.test(DEFAULT_REQUIRE_TLS) && config.get(ConfigKeys.DEFAULT_REQUIRE_TLS)) {
			((InternalEmailPopulatingBuilder) allDefaults).withTlsRequiredForOnwardDelivery();
		}
		if (includeProperty.test(DEFAULT_SEND_TO_ACCEPTED_RECIPIENTS)) {
			((InternalEmailPopulatingBuilder) allDefaults).withSendingToAcceptedRecipients(config.get(ConfigKeys.DEFAULT_SEND_TO_ACCEPTED_RECIPIENTS));
		}
		if (includeProperty.test(DEFAULT_TO_ADDRESS)) {
			if (includeProperty.test(DEFAULT_TO_NAME)) {
				recipientDefaults.withRecipients(config.get(ConfigKeys.DEFAULT_TO_NAME), true, TO, config.get(ConfigKeys.DEFAULT_TO_ADDRESS));
			} else {
				recipientDefaults.withRecipients(null, false, TO, verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_TO_ADDRESS)));
			}
		}
		if (includeProperty.test(DEFAULT_CC_ADDRESS)) {
			if (includeProperty.test(DEFAULT_CC_NAME)) {
				recipientDefaults.withRecipients(config.get(ConfigKeys.DEFAULT_CC_NAME), true, CC, config.get(ConfigKeys.DEFAULT_CC_ADDRESS));
			} else {
				recipientDefaults.withRecipients(null, false, CC, verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_CC_ADDRESS)));
			}
		}
		if (includeProperty.test(DEFAULT_BCC_ADDRESS)) {
			if (includeProperty.test(DEFAULT_BCC_NAME)) {
				recipientDefaults.withRecipients(config.get(ConfigKeys.DEFAULT_BCC_NAME), true, BCC, config.get(ConfigKeys.DEFAULT_BCC_ADDRESS));
			} else {
				recipientDefaults.withRecipients(null, false, BCC, verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_BCC_ADDRESS)));
			}
		}
		if (includeProperty.test(DEFAULT_CONTENT_TRANSFER_ENCODING)) {
			((InternalEmailPopulatingBuilder) allDefaults).withContentTransferEncoding(verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_CONTENT_TRANSFER_ENCODING)));
		}
		if (includeProperty.test(DEFAULT_PLAIN_TEXT_CONTENT_TRANSFER_ENCODING)) {
			((InternalEmailPopulatingBuilder) allDefaults).withPlainTextContentTransferEncoding(verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_PLAIN_TEXT_CONTENT_TRANSFER_ENCODING)));
		}
		if (includeProperty.test(DEFAULT_HTML_TEXT_CONTENT_TRANSFER_ENCODING)) {
			((InternalEmailPopulatingBuilder) allDefaults).withHTMLTextContentTransferEncoding(verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_HTML_TEXT_CONTENT_TRANSFER_ENCODING)));
		}
		if (includeProperty.test(DEFAULT_CALENDAR_TEXT_CONTENT_TRANSFER_ENCODING)) {
			((InternalEmailPopulatingBuilder) allDefaults).withCalendarTextContentTransferEncoding(verifyNonnullOrEmpty(config.get(ConfigKeys.DEFAULT_CALENDAR_TEXT_CONTENT_TRANSFER_ENCODING)));
		}
		if (includeProperty.test(DEFAULT_SUBJECT)) {
			allDefaults.withSubject(config.get(ConfigKeys.DEFAULT_SUBJECT));
		}

		if (allDefaults.getSmimeSigningConfig() == null && includeProperty.test(SMIME_SIGNING_KEYSTORE)) {
			allDefaults.signWithSmime(SmimeSigningConfig.builder()
					.pkcs12Config(Pkcs12Config.builder()
							.pkcs12Store(verifyNonnullOrEmpty(config.get(ConfigKeys.SMIME_SIGNING_KEYSTORE)))
							.storePassword(checkNonEmptyArgument(config.get(ConfigKeys.SMIME_SIGNING_KEYSTORE_PASSWORD), "Keystore password property"))
							.keyAlias(checkNonEmptyArgument(config.get(ConfigKeys.SMIME_SIGNING_KEY_ALIAS), "Key alias property"))
							.keyPassword(checkNonEmptyArgument(config.get(ConfigKeys.SMIME_SIGNING_KEY_PASSWORD), "Key password property"))
							.build())
					.signatureAlgorithm(includeProperty.test(SMIME_SIGNING_ALGORITHM) ? config.get(ConfigKeys.SMIME_SIGNING_ALGORITHM) : null)
					.build());
		}
		if (allDefaults.getSmimeEncryptionConfig() == null && includeProperty.test(SMIME_ENCRYPTION_CERTIFICATE)) {
			allDefaults.encryptWithSmime(SmimeEncryptionConfig.builder()
					.x509Certificate(verifyNonnullOrEmpty(config.get(ConfigKeys.SMIME_ENCRYPTION_CERTIFICATE)))
					.keyEncapsulationAlgorithm(includeProperty.test(SMIME_ENCRYPTION_KEY_ENCAPSULATION_ALGORITHM)
							? config.get(ConfigKeys.SMIME_ENCRYPTION_KEY_ENCAPSULATION_ALGORITHM) : null)
					.cipherAlgorithm(includeProperty.test(SMIME_ENCRYPTION_CIPHER) ? config.get(ConfigKeys.SMIME_ENCRYPTION_CIPHER) : null)
					.build());
		}
		if (allDefaults.getDkimConfig() == null && includeProperty.test(DKIM_PRIVATE_KEY_FILE_OR_DATA)) {
			val dkimConfigBuilder = DkimConfig.builder()
					.dkimSelector(verifyNonnullOrEmpty(config.get(ConfigKeys.DKIM_SELECTOR)))
					.dkimSigningDomain(verifyNonnullOrEmpty(config.get(ConfigKeys.DKIM_SIGNING_DOMAIN)))
					.useLengthParam(includeProperty.test(DKIM_SIGNING_USE_LENGTH_PARAM) ? config.get(ConfigKeys.DKIM_SIGNING_USE_LENGTH_PARAM) : null)
					.headerCanonicalization(includeProperty.test(DKIM_SIGNING_HEADER_CANONICALIZATION)
							? config.get(ConfigKeys.DKIM_SIGNING_HEADER_CANONICALIZATION) : null)
					.bodyCanonicalization(includeProperty.test(DKIM_SIGNING_BODY_CANONICALIZATION)
							? config.get(ConfigKeys.DKIM_SIGNING_BODY_CANONICALIZATION) : null)
					.signingAlgorithm(includeProperty.test(DKIM_SIGNING_ALGORITHM) ? config.get(ConfigKeys.DKIM_SIGNING_ALGORITHM) : null);
			if (includeProperty.test(DKIM_EXCLUDED_HEADERS_FROM_DEFAULT_SIGNING_LIST)) {
				dkimConfigBuilder.excludedHeadersFromDkimDefaultSigningList(config.get(ConfigKeys.DKIM_EXCLUDED_HEADERS_FROM_DEFAULT_SIGNING_LIST));
			}
			val dkimPrivateKeyFileOrData = verifyNonnullOrEmpty(config.get(ConfigKeys.DKIM_PRIVATE_KEY_FILE_OR_DATA));
			dkimConfigBuilder.dkimPrivateKeyData(DkimPrivateKeyPropertyResolver.resolve(dkimPrivateKeyFileOrData));
			allDefaults.signWithDomainKey(dkimConfigBuilder.build());
		}

		return allDefaults.buildEmail();
	}

	/**
	 * @see EmailGovernance#produceEmailApplyingDefaultsAndOverrides(Email)
	 */
	@Override
	@NotNull
	public Email produceEmailApplyingDefaultsAndOverrides(@Nullable Email provided) {
		return produceEmailApplyingDefaultsAndOverrides(provided, Collections.emptyList());
	}

	/** Earlier owners contribute mandatory comparison context only; this destination still owns all ordinary templates. */
	Email produceEmailApplyingDefaultsAndOverrides(@Nullable final Email provided, final List<EmailGovernanceImpl> additionalLockOwners) {
		final InternalEmailPopulatingBuilder builder = startCompletion(provided);
		final Map<EmailProperty, CollectionSelection<?>> selections = new EnumMap<>(EmailProperty.class);
		final SubmissionRestrictions archives = selectAddressHeaders(provided, builder, selections, additionalLockOwners);
		final List<ConfigurationResolution<List<String>>> headers = selectMessageContent(provided, builder, selections);
		selectReceiptRequests(provided, builder);
		selectContentEncodingAndProtection(provided, builder);
		final SubmissionRestrictions inherited = selectDeliveryEnvelope(provided, builder, archives);
		selectMessageIdentity(provided, builder);

		lockedEmailConfiguration.applyToComposed(builder, inherited, provided, emailDefaults, emailOverrides);
		restoreSelectedContentFacts(provided, builder, selections, headers);
		return finishCompletion(provided, builder);
	}

	/** Select only the fields needed for delivery. A normal build can resolve remote images and forwards. */
	Email previewDelivery(final Email supplied, final List<EmailGovernanceImpl> additionalLockOwners) {
		if (InternalEmail.requireInternalEmail(supplied).isExactEml()) {
			return prepareExactEmail(supplied);
		}
		final InternalEmailPopulatingBuilder builder = (InternalEmailPopulatingBuilder) emailBuilder.startingBlank();
		final SubmissionRestrictions archives = selectAddressHeaders(supplied, builder, new EnumMap<>(EmailProperty.class), additionalLockOwners);
		selectMetadataForLocks(supplied, builder, additionalLockOwners);
		final SubmissionRestrictions inherited = selectDeliveryEnvelope(supplied, builder, archives);
		// A Newsgroups field can add a non-mailbox destination even when it looks like an SMTP address.
		builder.retainReceivedHeaders(HeaderSettings.snapshot(EmailConfigurationResolver.headerResolutions(supplied, emailDefaults, emailOverrides)));
		lockedEmailConfiguration.applyToComposed(builder, inherited, supplied, emailDefaults, emailOverrides);
		builder.validateProtectionFamilies();
		return new InternalEmail(builder);
	}

	/** Earlier owners check the selected values, including overrides that the caller did not suppress. */
	private void selectMetadataForLocks(final Email supplied, final InternalEmailPopulatingBuilder builder,
			final List<EmailGovernanceImpl> additionalLockOwners) {
		if (locksOf(config).isEmpty() && additionalLockOwners.isEmpty()) {
			return;
		}
		if (locksOf(config).contains(DEFAULT_SUBJECT)
				|| additionalLockOwners.stream().anyMatch(owner -> locksOf(owner.config).contains(DEFAULT_SUBJECT))) {
			selectSubject(supplied, builder);
		}
		// A partial lock, such as a DKIM selector, needs the rest of the selected configuration even on the first route.
		if (lockedEmailConfiguration.requiresEncodingOrProtection()
				|| additionalLockOwners.stream().anyMatch(owner -> owner.lockedEmailConfiguration.requiresEncodingOrProtection())) {
			selectContentEncodingAndProtection(supplied, builder);
		}
	}

	private InternalEmailPopulatingBuilder startCompletion(@Nullable final Email provided) {
		final MimeMessage emailToForward = resolveEmailProperty(provided, EmailProperty.MAIL_TO_FORWARD, Email::getEmailToForward);
		final InternalEmailPopulatingBuilder builder = (InternalEmailPopulatingBuilder) (emailToForward == null
				? emailBuilder.startingBlank() : emailBuilder.forwarding(emailToForward));
		retainTemplateSuppression(provided, builder);
		return builder;
	}

	private SubmissionRestrictions selectAddressHeaders(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder,
			final Map<EmailProperty, CollectionSelection<?>> collectionSelections, final List<EmailGovernanceImpl> additionalLockOwners) {
		final Recipient fromRecipient = resolveEmailProperty(provided, EmailProperty.FROM_RECIPIENT, Email::getFromRecipient);
		final CollectionSelection<Recipient> replyToSelection = resolveEmailRecipientSelection(provided, EmailProperty.REPLYTO_RECIPIENT, additionalLockOwners);
		collectionSelections.put(EmailProperty.REPLYTO_RECIPIENT, replyToSelection);
		final List<Recipient> replyToRecipients = replyToSelection.getValues();

		ofNullable(fromRecipient).ifPresent(builder::from);
		builder.withReplyTo(replyToRecipients);
		SubmissionRestrictions archives = restrictionsOf(provided);
		for (EmailProperty field : new EmailProperty[] {EmailProperty.TO_RECIPIENTS, EmailProperty.CC_RECIPIENTS, EmailProperty.BCC_RECIPIENTS}) {
			final CollectionSelection<Recipient> selectedRecipients = resolveEmailRecipientSelection(provided, field, additionalLockOwners);
			collectionSelections.put(field, selectedRecipients);
			builder.withRecipients(selectedRecipients.getValues());
			if (field == EmailProperty.BCC_RECIPIENTS) {
				archives = archives.withSelectedArchives(
						selectedArchives(selectedRecipients, ConfigurationOrigin.Kind.OVERRIDE),
						selectedArchives(selectedRecipients, ConfigurationOrigin.Kind.DEFAULT));
			}
		}

		return archives;
	}

	private void selectReceiptRequests(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		final Recipient fromRecipient = builder.getFromRecipient();
		final List<Recipient> replyToRecipients = builder.getReplyToRecipients();
		val useReturnReceiptTo = resolveEmailProperty(provided, EmailProperty.USE_RETURN_RECEIPT_TO, Email::getUseReturnReceiptTo);
		if (TRUE.equals(useReturnReceiptTo)) {
			List<Recipient> returnReceiptToRecipients = resolveEmailProperty(provided, EmailProperty.RETURN_RECEIPT_TO, email -> nullableRecipients(email.getReturnReceiptToRecipients()));
			if (returnReceiptToRecipients != null) {
				builder.withReturnReceiptTo(returnReceiptToRecipients);
			} else if (!replyToRecipients.isEmpty()) {
				builder.withReturnReceiptTo(replyToRecipients);
			} else if (fromRecipient != null) {
				builder.withReturnReceiptTo(fromRecipient);
			} else {
				builder.withReturnReceiptTo();
			}
		} else if (Boolean.FALSE.equals(useReturnReceiptTo)) {
			builder.withReturnReceiptToState(false, null);
		}

		val useDispositionNotificationTo = resolveEmailProperty(provided, EmailProperty.USE_DISPOSITION_NOTIFICATION_TO, Email::getUseDispositionNotificationTo);
		if (TRUE.equals(useDispositionNotificationTo)) {
			List<Recipient> dispositionNotificationToRecipients = resolveEmailProperty(provided, EmailProperty.DISPOSITION_NOTIFICATION_TO, email -> nullableRecipients(email.getDispositionNotificationToRecipients()));
			if (dispositionNotificationToRecipients != null) {
				builder.withDispositionNotificationTo(dispositionNotificationToRecipients);
			} else if (!replyToRecipients.isEmpty()) {
				builder.withDispositionNotificationTo(replyToRecipients);
			} else if (fromRecipient != null) {
				builder.withDispositionNotificationTo(fromRecipient);
			} else {
				builder.withDispositionNotificationTo();
			}
		} else if (Boolean.FALSE.equals(useDispositionNotificationTo)) {
			builder.withDispositionNotificationToState(false, null);
		}
	}

	private List<ConfigurationResolution<List<String>>> selectMessageContent(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder,
			final Map<EmailProperty, CollectionSelection<?>> collectionSelections) {
		selectSubject(provided, builder);
		builder.withPlainText(resolveEmailProperty(provided, EmailProperty.BODY_TEXT, Email::getPlainText));
		builder.withHTMLText(resolveEmailProperty(provided, EmailProperty.BODY_HTML, Email::getHTMLText));
		final Email calendarSource = resolveCalendarSource(provided);
		if (calendarSource != null) {
			builder.withCalendarText(requireNonNull(calendarSource.getCalendarMethod(), "calendarMethod"),
					requireNonNull(calendarSource.getCalendarText(), "calendarText"));
		}
		final List<ConfigurationResolution<List<String>>> headers = EmailConfigurationResolver.headerResolutions(provided, emailDefaults, emailOverrides);
		builder.retainReceivedHeaders(HeaderSettings.snapshot(headers));
		final CollectionSelection<AttachmentResource> selectedAttachments = EmailConfigurationResolver.collectionSelection(
				provided, emailDefaults, emailOverrides, EmailProperty.ATTACHMENTS, Email::getAttachments, EmailConfigurationResolver::sameResource);
		final CollectionSelection<AttachmentResource> selectedImages = EmailConfigurationResolver.collectionSelection(
				provided, emailDefaults, emailOverrides, EmailProperty.EMBEDDED_IMAGES, Email::getEmbeddedImages, EmailConfigurationResolver::sameResource);
		collectionSelections.put(EmailProperty.ATTACHMENTS, selectedAttachments);
		collectionSelections.put(EmailProperty.EMBEDDED_IMAGES, selectedImages);
		builder.withAttachments(selectedAttachments.getValues()).withEmbeddedImages(selectedImages.getValues());
		return headers;
	}

	private void selectMessageIdentity(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		ofNullable(resolveEmailProperty(provided, EmailProperty.SENT_DATE, Email::getSentDate)).ifPresent(builder::fixingSentDate);
		GovernedEmailInspection.selectMessageId(builder, provided, emailDefaults, emailOverrides);
	}

	private void selectSubject(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		builder.withSubject(resolveEmailProperty(provided, EmailProperty.SUBJECT, Email::getSubject));
	}

	private void selectContentEncodingAndProtection(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		ofNullable(resolveEmailProperty(provided, EmailProperty.CONTENT_TRANSFER_ENCODING, Email::getContentTransferEncoding)).ifPresent(builder::withContentTransferEncoding);
		ofNullable(resolveEmailProperty(provided, EmailProperty.PLAIN_TEXT_CONTENT_TRANSFER_ENCODING, Email::getPlainTextContentTransferEncoding)).ifPresent(builder::withPlainTextContentTransferEncoding);
		ofNullable(resolveEmailProperty(provided, EmailProperty.HTML_TEXT_CONTENT_TRANSFER_ENCODING, Email::getHTMLTextContentTransferEncoding)).ifPresent(builder::withHTMLTextContentTransferEncoding);
		ofNullable(resolveEmailProperty(provided, EmailProperty.CALENDAR_TEXT_CONTENT_TRANSFER_ENCODING, Email::getCalendarTextContentTransferEncoding)).ifPresent(builder::withCalendarTextContentTransferEncoding);
		ofNullable(resolveEmailProperty(provided, EmailProperty.SMIME_SIGNING_CONFIG, Email::getSmimeSigningConfig)).ifPresent(builder::signWithSmime);
		ofNullable(resolveEmailProperty(provided, EmailProperty.SMIME_ENCRYPTION_CONFIG, Email::getSmimeEncryptionConfig)).ifPresent(builder::encryptWithSmime);
		ofNullable(resolveEmailProperty(provided, EmailProperty.OPENPGP_SIGNING_CONFIG, Email::getOpenPgpSigningConfig))
				.ifPresent(builder::signWithOpenPgp);
		ofNullable(resolveEmailProperty(provided, EmailProperty.OPENPGP_ENCRYPTION_CONFIG, Email::getOpenPgpEncryptionConfig))
				.ifPresent(builder::encryptWithOpenPgp);
		ofNullable(resolveEmailProperty(provided, EmailProperty.DKIM_SIGNING_CONFIG, Email::getDkimConfig)).ifPresent(builder::signWithDomainKey);
	}

	private SubmissionRestrictions selectDeliveryEnvelope(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder,
			final SubmissionRestrictions archives) {
		final List<Recipient> overrideReceivers = resolveEmailCollectionProperty(provided, EmailProperty.OVERRIDE_RECEIVERS,
				Email::getOverrideReceivers, Objects::equals);
		if (!overrideReceivers.isEmpty()) {
			builder.withOverrideReceivers(overrideReceivers);
		}
		builder.withBounceTo(resolveEmailProperty(provided, EmailProperty.BOUNCETO_RECIPIENT, Email::getBounceToRecipient));
		final Email notificationSource = selectedComponentSource(provided, EmailProperty.DELIVERY_STATUS_NOTIFICATION, Email::getDeliveryStatusNotification);
		if (notificationSource != null) {
			builder.withDeliveryStatusNotification(notificationSource.getDeliveryStatusNotification());
		}
		if (TRUE.equals(resolveEmailProperty(provided, EmailProperty.TLS_REQUIRED_FOR_ONWARD_DELIVERY, email -> email.isTlsRequiredForOnwardDelivery() ? Boolean.TRUE : null))) {
			builder.withTlsRequiredForOnwardDelivery();
		}
		ofNullable(resolveEmailProperty(provided, EmailProperty.SENDING_TO_ACCEPTED_RECIPIENTS, Email::getSendingToAcceptedRecipients))
				.ifPresent(builder::withSendingToAcceptedRecipients);
		final boolean mandatoryNotification = notificationSource != null && notificationSource.isDeliveryStatusNotificationRequired();
		return mandatoryNotification ? archives.requiringNotification() : archives;
	}

	private void restoreSelectedContentFacts(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder,
			final Map<EmailProperty, CollectionSelection<?>> collectionSelections,
			final List<ConfigurationResolution<List<String>>> selectedHeaders) {
		builder.retainConfidentialContentState(resolveConfidentialReuse(provided, collectionSelections));
		GovernedEmailInspection.restoreReceivedAssociations(builder, provided, emailDefaults, emailOverrides,
				collectionSelections, lockedEmailConfiguration::replacesInspection);
		builder.retainExplicitHeaderNames(resolveSelectedHeaderNames(provided, selectedHeaders, InternalEmail::getExplicitHeaderNames));
		builder.retainConfidentialHeaderNames(resolveConfidentialHeaderNames(provided, selectedHeaders,
				builder, collectionSelections));
	}

	private static Email finishCompletion(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		final InternalEmail completed = InternalEmail.requireInternalEmail(builder.buildEmail());
		completed.setUserProvidedEmail(provided);
		completed.markAsDefaultsAndOverridesApplied();
		return completed;
	}

	private Set<String> resolveConfidentialHeaderNames(final Email provided, final List<ConfigurationResolution<List<String>>> selectedHeaders,
			final InternalEmailPopulatingBuilder current, final Map<EmailProperty, CollectionSelection<?>> collections) {
		final Set<String> names = resolveSelectedHeaderNames(provided, selectedHeaders, InternalEmail::getConfidentialHeaderNames);
		// Receipt output follows its typed destinations, independently of retained generic header groups.
		names.remove("Disposition-Notification-To");
		names.remove("Return-Receipt-To");
		final boolean privateDefault = confidentialReceiptDefaultSource(provided, collections);
		if (TRUE.equals(current.getUseDispositionNotificationTo()) && !current.getDispositionNotificationToRecipients().isEmpty()
				&& confidentialReceiptSource(provided, "Disposition-Notification-To", EmailProperty.DISPOSITION_NOTIFICATION_TO,
						Email::getDispositionNotificationToRecipients, privateDefault)) names.add("Disposition-Notification-To");
		if (TRUE.equals(current.getUseReturnReceiptTo()) && !current.getReturnReceiptToRecipients().isEmpty()
				&& confidentialReceiptSource(provided, "Return-Receipt-To", EmailProperty.RETURN_RECEIPT_TO,
						Email::getReturnReceiptToRecipients, privateDefault)) names.add("Return-Receipt-To");
		return names;
	}

	private boolean confidentialReceiptSource(final Email provided, final String name, final EmailProperty property,
			final Function<Email, List<Recipient>> recipients, final boolean privateDefault) {
		final Email owner = selectedComponentSource(provided, property, email -> nullableRecipients(recipients.apply(email)));
		if (owner != null) return InternalEmail.requireInternalEmail(owner).getConfidentialHeaderNames().contains(name);
		return privateDefault;
	}

	private boolean confidentialReceiptDefaultSource(final Email provided, final Map<EmailProperty, CollectionSelection<?>> collections) {
		// Match the sources used when completing destinations, before locks can replace the From or Reply-To fields.
		final CollectionSelection<?> replyTo = collections.get(EmailProperty.REPLYTO_RECIPIENT);
		if (!replyTo.getOccurrences().isEmpty()) {
			for (final CollectionOccurrence<?> occurrence : replyTo.getOccurrences()) {
				final Email owner = selectedOwner(provided, occurrence.getOrigin());
				if (owner != null && owner.getInspection().getReplyToRecipients().getDecryptions().stream()
						.anyMatch(attempt -> attempt.getStatus() == org.simplejavamail.api.email.DecryptionStatus.DECRYPTED)) return true;
			}
			return false;
		}
		final Email from = selectedComponentSource(provided, EmailProperty.FROM_RECIPIENT, Email::getFromRecipient);
		return from != null && from.getInspection().getFromRecipient().getDecryptions().stream()
				.anyMatch(attempt -> attempt.getStatus() == org.simplejavamail.api.email.DecryptionStatus.DECRYPTED);
	}

	private Set<String> resolveSelectedHeaderNames(final Email provided, final List<ConfigurationResolution<List<String>>> selectedHeaders,
			final Function<InternalEmail, Set<String>> namesFromSource) {
		final Set<String> names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
		for (ConfigurationResolution<List<String>> header : selectedHeaders) {
			if (header.getSelected() == null) continue;
			final Email owner = selectedOwner(provided, header.getSelected().getOrigin().getKind());
			final String name = header.getSetting().getName();
			if (owner != null && namesFromSource.apply(InternalEmail.requireInternalEmail(owner)).contains(name)) names.add(name);
		}
		return names;
	}

	/** Template content may carry a helper obligation, but deliberate permission belongs only to the submitted draft. */
	private ConfidentialContentState resolveConfidentialReuse(final Email provided,
			final Map<EmailProperty, CollectionSelection<?>> collections) {
		final ConfidentialContentState submitted = provided == null
				? ConfidentialContentState.none()
				: InternalEmail.requireInternalEmail(provided).getConfidentialContentState();
		final Set<ConfidentialContentState.Component> required =
				EnumSet.noneOf(ConfidentialContentState.Component.class);
		for (ConfidentialContentState.Component component :
				ConfidentialContentState.Component.values()) {
			if (submitted.requires(component)) required.add(component);
		}
		retainSelectedHelperRequirement(required, selectedComponentSource(provided, EmailProperty.BODY_TEXT, Email::getPlainText),
				ConfidentialContentState.Component.PLAIN_TEXT);
		retainSelectedHelperRequirement(required, selectedComponentSource(provided, EmailProperty.BODY_HTML, Email::getHTMLText),
				ConfidentialContentState.Component.HTML_TEXT);
		retainSelectedHelperRequirement(required, selectedComponentSource(provided, EmailProperty.MAIL_TO_FORWARD, Email::getEmailToForward),
				ConfidentialContentState.Component.FORWARDED_MESSAGE);
		retainTemplateResourceRequirements(required, collections, emailDefaults, ConfigurationOrigin.Kind.DEFAULT);
		retainTemplateResourceRequirements(required, collections, emailOverrides, ConfigurationOrigin.Kind.OVERRIDE);
		return ConfidentialContentState.requiring(required, submitted.isUnencryptedContentAllowed());
	}

	private static void retainTemplateResourceRequirements(final Set<ConfidentialContentState.Component> required,
			final Map<EmailProperty, CollectionSelection<?>> collections, final Email template,
			final ConfigurationOrigin.Kind origin) {
		if (collections.get(EmailProperty.EMBEDDED_IMAGES).getOccurrences().stream().anyMatch(occurrence -> occurrence.getOrigin() == origin)) {
			retainSelectedHelperRequirement(required, template, ConfidentialContentState.Component.EMBEDDED_IMAGES);
		}
		if (collections.get(EmailProperty.ATTACHMENTS).getOccurrences().stream().anyMatch(occurrence -> occurrence.getOrigin() == origin)) {
			retainSelectedHelperRequirement(required, template, ConfidentialContentState.Component.ATTACHMENTS);
		}
	}

	private Email selectedComponentSource(final Email provided, final EmailProperty property, final Function<Email, ?> getter) {
		return EmailConfigurationResolver.scalar(provided, emailDefaults, emailOverrides, property,
				email -> getter.apply(email) == null ? null : email).valueOrNull();
	}

	@Nullable
	private Email selectedOwner(@Nullable final Email provided, final ConfigurationOrigin.Kind origin) {
		return origin == ConfigurationOrigin.Kind.SUBMITTED ? provided : selectedTemplate(origin);
	}

	private Email selectedTemplate(final ConfigurationOrigin.Kind origin) {
		switch (origin) {
			case DEFAULT: return emailDefaults;
			case OVERRIDE: return emailOverrides;
			default: throw new IllegalStateException("Unexpected template origin: " + origin);
		}
	}

	private static void retainSelectedHelperRequirement(
			final Set<ConfidentialContentState.Component> required,
			final Email source, final ConfidentialContentState.Component component) {
		if (source != null && InternalEmail.requireInternalEmail(source).getConfidentialContentState().requires(component)) required.add(component);
	}

	/** Only envelope-compatible locks apply here; ordinary templates never rewrite exact EML. */
	public Email prepareExactEmail(final Email email) {
		if (locksOf(config).isEmpty()) {
			return email;
		}
		lockedEmailConfiguration.verifyExactCompatibility(email);
		final InternalEmailPopulatingBuilder builder = (InternalEmailPopulatingBuilder) emailBuilder.copying(email);
		// Explicit receivers preserve the exact headers while allowing required envelope-only destinations to be added.
		if (builder.getOverrideReceivers().isEmpty()) {
			builder.withOverrideReceivers(email.getRecipients());
		}
		lockedEmailConfiguration.applyToExact(builder, email);
		GovernedEmailInspection.restoreExactAssociations(builder, email,
				lockedEmailConfiguration.replacesInspection(EmailProperty.BOUNCETO_RECIPIENT));
		return InternalEmail.requireInternalEmail(email).copyPreservingSource(builder);
	}

	SimpleJavaMailConfig configuration() {
		return config;
	}

	/** Apply a traversed owner's mandatory message locks after the selected destination's ordinary templates, without importing another template. */
	Email applyLocksToPreparedEmail(final Email email) {
		if (locksOf(config).isEmpty()) {
			return email;
		}
		if (InternalEmail.requireInternalEmail(email).isExactEml()) {
			return prepareExactEmail(email);
		}
		final InternalEmailPopulatingBuilder builder = (InternalEmailPopulatingBuilder) emailBuilder.copying(email);
		lockedEmailConfiguration.applyToComposed(builder, restrictionsOf(email), email);
		GovernedEmailInspection.restoreUntouchedRecipientsAfterLocks(builder, email, lockedEmailConfiguration::replacesInspection);
		return finishCompletion(email, builder);
	}

	private static SubmissionRestrictions restrictionsOf(@Nullable final Email email) {
		return email == null ? SubmissionRestrictions.none() : InternalEmail.requireInternalEmail(email).getSubmissionRestrictions();
	}

	/** Only a template occurrence that survived suppression and duplicate matching can bring a private address with it. */
	private List<Recipient> selectedArchives(final CollectionSelection<Recipient> bcc, final ConfigurationOrigin.Kind origin) {
		final List<Recipient> required = restrictionsOf(selectedTemplate(origin)).archiveRecipients();
		if (required.isEmpty() || bcc.getOccurrences().isEmpty()) {
			return List.of();
		}
		final List<Recipient> archive = new ArrayList<>();
		for (final CollectionOccurrence<Recipient> occurrence : bcc.getOccurrences()) {
			if (occurrence.getOrigin() == origin && required.contains(occurrence.getValue())) {
				archive.add(occurrence.getValue());
			}
		}
		return archive;
	}

	private static void retainTemplateSuppression(@Nullable final Email provided, final InternalEmailPopulatingBuilder builder) {
		if (provided == null) {
			return;
		}
		builder.ignoringDefaults(provided.isIgnoreDefaults());
		builder.ignoringOverrides(provided.isIgnoreOverrides());
		if (provided.getPropertiesNotToApplyDefaultValueFor() != null) {
			builder.dontApplyDefaultValueFor(provided.getPropertiesNotToApplyDefaultValueFor().toArray(new EmailProperty[0]));
		}
		if (provided.getPropertiesNotToApplyOverrideValueFor() != null) {
			builder.dontApplyOverrideValueFor(provided.getPropertiesNotToApplyOverrideValueFor().toArray(new EmailProperty[0]));
		}
	}

	@Nullable
	private Email resolveCalendarSource(@Nullable final Email provided) {
		return EmailConfigurationResolver.calendarSource(provided, emailDefaults, emailOverrides);
	}

	@Nullable
	private static List<Recipient> nullableRecipients(final List<Recipient> recipients) {
		return recipients.isEmpty() ? null : recipients;
	}

	@Nullable
	private <T> T resolveEmailProperty(@Nullable final Email email, final EmailProperty property, final Function<Email, T> getter) {
		return EmailConfigurationResolver.scalar(email, emailDefaults, emailOverrides, property, getter).valueOrNull();
	}

	@NotNull
	private <T> List<T> resolveEmailCollectionProperty(@Nullable final Email email, final EmailProperty property,
			final Function<Email, ? extends Collection<T>> getter, final BiPredicate<T, T> sameValue) {
		return EmailConfigurationResolver.collection(email, emailDefaults, emailOverrides, property, getter, sameValue);
	}

	@NotNull
	private CollectionSelection<Recipient> resolveEmailRecipientSelection(@Nullable final Email email, @NotNull final EmailProperty emailProperty,
			final List<EmailGovernanceImpl> additionalLockOwners) {
		final List<Recipient> archives = emailProperty == EmailProperty.BCC_RECIPIENTS
				? archivesForComparison(email, additionalLockOwners) : List.of();
		final var getter = recipientGetter(emailProperty, archives);
		return EmailConfigurationResolver.collectionSelection(email, emailDefaults, emailOverrides, emailProperty, getter,
				(first, second) -> recipientForComparison(first, emailProperty, additionalLockOwners, archives)
						.equals(recipientForComparison(second, emailProperty, additionalLockOwners, archives)));
	}

	private Function<Email, List<Recipient>> recipientGetter(final EmailProperty property, final List<Recipient> archives) {
		switch (property) {
			case REPLYTO_RECIPIENT: return Email::getReplyToRecipients;
			case TO_RECIPIENTS: return Email::getToRecipients;
			case CC_RECIPIENTS: return Email::getCcRecipients;
			case BCC_RECIPIENTS: return source -> SubmissionRestrictions.separatePrivateCopies(source.getBccRecipients(), archives);
			default: throw new IllegalArgumentException("Not a recipient collection: " + property);
		}
	}

	/** Match each source in the same form that a completed draft will carry into the next pass. */
	private List<Recipient> archivesForComparison(@Nullable final Email supplied,
			final List<EmailGovernanceImpl> additionalLockOwners) {
		final List<Recipient> archives = new ArrayList<>(restrictionsOf(supplied).archiveRecipients());
		archives.addAll(EmailConfigurationResolver.eligibleTemplateArchives(supplied, emailDefaults, emailOverrides));
		archives.addAll(lockedEmailConfiguration.lockedCopies());
		for (EmailGovernanceImpl owner : additionalLockOwners) {
			archives.addAll(owner.lockedEmailConfiguration.lockedCopies());
		}
		return archives;
	}

	private Recipient recipientForComparison(final Recipient recipient, final EmailProperty field,
			final List<EmailGovernanceImpl> additionalLockOwners, final List<Recipient> archives) {
		Recipient completed = lockedEmailConfiguration.recipientAfterNameCompletion(recipient, field);
		for (final EmailGovernanceImpl owner : additionalLockOwners) {
			completed = owner.lockedEmailConfiguration.recipientAfterNameCompletion(completed, field);
		}
		return SubmissionRestrictions.forArchiveComparison(completed, archives);
	}

}
