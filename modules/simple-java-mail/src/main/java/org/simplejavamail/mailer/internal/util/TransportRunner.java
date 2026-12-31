package org.simplejavamail.mailer.internal.util;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.api.mailer.spi.MailTransportResult;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.util.SmtpMailboxes;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.MailSendAttempt;
import org.simplejavamail.mailer.internal.MailSendDiagnosticsRecorder;
import org.simplejavamail.mailer.internal.MailSendProgressScope;
import org.simplejavamail.mailer.internal.MailSubmissionReceiptImpl;
import org.simplejavamail.mailer.internal.MailerException;
import org.simplejavamail.mailer.internal.SessionBasedEmailToMimeMessageConverter;
import org.slf4j.Logger;

import java.time.Instant;
import java.util.Collections;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.simplejavamail.internal.util.MiscUtil.asInternetAddresses;
import static org.slf4j.LoggerFactory.getLogger;

/**
 * Sends mail through a selected pooled transport when available, or a direct Jakarta Mail transport otherwise.
 * <p>
 * Selection remains separate from acquisition so the selected destination keeps ownership of its allowance and connection facts.
 * <p>
 * <strong>Note</strong> that <a href="https://stackoverflow.com/a/12733317/441662">
 *     multiple threads can safely use a Session</a>, but are synchronized in the Transport connection.
 */
public class TransportRunner {

	private static final Logger LOGGER = getLogger(TransportRunner.class);

	/** Sends through an already-acquired connection. The owning connection route has returned before this method can be invoked. */
	public static MailSubmissionReceipt sendMessageOnTransport(final Transport transport, final Session actualSessionUsed, final Email email,
			final MailSendControl control, final MailSendAttempt attempt, final SendingAllowance.Reservation allowance)
			throws MessagingException {
		return sendMessageOnTransport(transport, actualSessionUsed, email, control, attempt, allowance, null);
	}

	/** A lease owner supplies private invocation identity so an earlier local failure cannot attest to this call's connection health. */
	static MailSubmissionReceipt sendMessageOnTransport(final Transport transport, final Session actualSessionUsed, final Email email,
			final MailSendControl control, final MailSendAttempt attempt, final SendingAllowance.Reservation allowance,
			@Nullable final Object preparationOwner) throws MessagingException {
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		final PreparedMail preparedMail;
		try {
			diagnostics.connectionAcquired(transport);
			control.checkStopped();
			diagnostics.startMimePreparation();
			preparedMail = prepareMailForSubmission(actualSessionUsed, email, preparationOwner);
		} catch (final RuntimeException failure) {
			attempt.submissionFailed(failure);
			diagnostics.failed();
			throw attempt.translateSubmissionFailure(control, failure);
		} catch (final Error failure) {
			attempt.submissionFailed(failure);
			diagnostics.failed();
			throw failure;
		}
		// An adapter refusal describes the prepared delivery list, including any mailbox normalization by Jakarta Mail.
		try {
			final MailSubmissionReceipt receipt = sendPreparedMessageOnTransport(transport, preparedMail, email.getId(), email.getSubject(),
					control, attempt, allowance);
			try {
				LOGGER.trace("...email sent");
			} catch (RuntimeException ignored) {
				// The caller still needs the receipt that the provider just returned.
			}
			return receipt;
		} catch (final RuntimeException failure) {
			throw attempt.translateSubmissionFailure(control, failure);
		}
	}

	/** This local boundary has not entered provider submission, even when envelope validation uses a checked compatibility exception. */
	private static PreparedMail prepareMailForSubmission(final Session session, final Email email, @Nullable final Object preparationOwner) {
		try {
			return SessionBasedEmailToMimeMessageConverter.convertAndLogPreparedMail(session, email);
		} catch (MessagingException failure) {
			throw new LocalPreparationException(failure, preparationOwner);
		}
	}

	/** Recognize producer-owned evidence, rather than trusting an application/provider exception's kind and cause. */
	static boolean isLocalPreparationCompatibilityFailure(final Throwable failure, @Nullable final Object preparationOwner) {
		return preparationOwner != null && failure instanceof LocalPreparationException
				&& ((LocalPreparationException) failure).preparationOwner == preparationOwner
				&& failure.getCause() instanceof MailTransportCompatibilityException;
	}

	private static final class LocalPreparationException extends MailerException {
		private static final long serialVersionUID = 1L;
		@Nullable private final transient Object preparationOwner;

		private LocalPreparationException(final MessagingException cause, @Nullable final Object preparationOwner) {
			super(MailFailureKind.PREPARATION, "Unable to prepare the email's MIME content or SMTP envelope; no provider submission was started.", cause);
			this.preparationOwner = preparationOwner;
		}
	}

	/** Captures provider-specific replay options once; it neither submits nor owns the supplied transport. */
	public static PreparedMail prepareForRepeatedSubmission(final Transport transport, final PreparedMail original, final MimeMessage frozen)
			throws MessagingException {
		return MailTransportAdapterResolver.prepareForRepeatedSubmission(transport, original, frozen);
	}

	/**
	 * Runs one physical attempt without freezing a logical terminal failure. The retry owner decides whether the captured
	 * refusal is intermediate; ordinary sending retains its existing translating boundary above.
	 */
	public static MailSubmissionReceipt sendPreparedMessageOnTransport(final Transport transport, final PreparedMail preparedMail,
			@Nullable final String messageId, @Nullable final String subject, final MailSendControl control, final MailSendAttempt attempt,
			final SendingAllowance.Reservation allowance) throws MessagingException {
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		try {
			diagnostics.effectiveMessageId(messageId);
			final MailTransportResult result = invokePreparedSubmission(transport, preparedMail, control, attempt, allowance);
			final MailSubmissionReceipt receipt = recordSubmissionReceipt(messageId, preparedMail, result, attempt);
			if (!result.isSuccessful()) {
				throw buildSubmissionException(messageId, subject, result, receipt);
			}
			return receipt;
		} catch (MessagingException failure) {
			attempt.submissionFailed(failure);
			diagnostics.failed();
			final MailSubmissionReceipt previous = attempt.previousRefusalReceipt();
			if (previous != null) {
				throw new MailSubmissionException("The next submission could not start. The receipt describes the previous SMTP refusal.",
						failure, previous);
			}
			final MailTransportResult result = MailTransportResult.failed(failure, null).withEnvelopeRecipients(preparedMail.getRecipients());
			final MailSubmissionReceipt receipt = recordSubmissionReceipt(messageId, preparedMail, result, attempt);
			throw buildSubmissionException(messageId, subject, result, receipt);
		} catch (RuntimeException | Error failure) {
			attempt.submissionFailed(failure);
			diagnostics.failed();
			throw failure;
		}
	}

	/** Observe the opaque callback itself, without inventing SMTP acceptance or connection details for its implementation. */
	public static void invokeCustomMailer(final OperationalConfig operationalConfig, final Session session, final Email email,
			final MimeMessage message, final MailSendAttempt attempt,
			final SendingAllowance.Reservation allowance, final MailSendControl control) {
		attempt.diagnostics().startSubmission();
		enterSubmission(control, allowance, attempt, true);
		try {
			invokeCustomSubmission(operationalConfig, session, email, message);
			attempt.diagnostics().customSubmissionReturned();
		} catch (RuntimeException failure) {
			attempt.submissionFailed(failure);
			throw attempt.translateSubmissionFailure(control, failure);
		} catch (Error failure) {
			attempt.submissionFailed(failure);
			throw failure;
		}
	}

	private static void invokeCustomSubmission(final OperationalConfig config, final Session session, final Email email, final MimeMessage message) {
		try {
			config.getCustomMailer().sendMessage(config, session, email, message);
		} catch (RuntimeException | Error failure) {
			throw failure;
		} catch (Throwable unexpected) {
			throw new MailerException(MailFailureKind.SUBMISSION,
					"The custom mailer failed without reporting a result. Check before sending this email again.", unexpected);
		}
	}

	private static MailTransportResult invokePreparedSubmission(final Transport transport, final PreparedMail preparedMail, final MailSendControl control,
			final MailSendAttempt attempt, final SendingAllowance.Reservation allowance)
			throws MessagingException {
		control.checkStopped();
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		diagnostics.startSubmission();
		try (MailSendProgressScope progress = diagnostics.openProgressScope(false, control)) {
			return MailTransportAdapterResolver.sendMessage(transport, preparedMail,
					() -> enterSubmission(control, allowance, attempt, false), progress)
					.withEnvelopeRecipients(preparedMail.getRecipients());
		}
	}

	/** Adapter selection can take time. Even an unlimited send must honor a stop before committing this attempt. */
	private static void enterSubmission(final MailSendControl control, final SendingAllowance.Reservation allowance,
			final MailSendAttempt attempt, final boolean customMailer) {
		control.checkStopped();
		allowance.commit(control);
		attempt.submissionInvoked(customMailer);
	}

	private static MailSubmissionReceipt recordSubmissionReceipt(@Nullable final String messageId, final PreparedMail preparedMail,
			final MailTransportResult result, final MailSendAttempt attempt) {
		final MailSubmissionReceipt receipt = buildReceipt(messageId, preparedMail.getRecipients(), result);
		attempt.submissionReturned(receipt, result.isSuccessful());
		return receipt;
	}

	public static void connect(@NotNull final OperationalConfig configuration, @NotNull final Session session)
			throws MessagingException {
		runOnSessionTransport(configuration, session, (transport, actualSessionUsed) -> {
			// the fact that we reached here means a connection was made successfully
			LOGGER.debug("...connection successful");
			return null;
		});
	}

	/**
	 * Freezes prepared recipient intent without repeating rendering or provider-envelope validation. A raw address-parse failure leaves the
	 * legacy typed view available; inspection alone must not add a validation gate to logging-only or opaque CustomMailer processing.
	 */
	@Nullable
	public static MailTransportResult capturePreparedRecipients(@NotNull final Email email, @NotNull final MimeMessage message)
			throws MessagingException {
		try {
			final Address[] recipients = SessionBasedEmailToMimeMessageConverter.resolveEnvelopeRecipients(email, message);
			return MailTransportResult.unknown(null).withEnvelopeRecipients(SmtpMailboxes.expand(recipients));
		} catch (AddressException uninterpretableRecipientHeader) {
			return null;
		}
	}

	/** Builds after the attempt returns, retaining captured intent rather than later mutations of a borrowed MIME message. */
	@NotNull
	public static MailSubmissionReceipt buildPreparedReceipt(@NotNull final Email email, @Nullable final MailTransportResult preparedRecipients) {
		return preparedRecipients == null
				? buildReceipt(email, (SmtpServerResponse) null)
				: buildReceiptFromResult(email.getId(), preparedRecipients);
	}

	@NotNull
	public static MailSubmissionReceipt buildReceipt(@NotNull final Email email, @Nullable final SmtpServerResponse smtpServerResponse) {
		if (smtpServerResponse != null) {
			final boolean accepted = smtpServerResponse.isPositiveCompletionReply();
			return MailSubmissionReceiptImpl.builder()
				.emailId(email.getId())
				.smtpResponse(smtpServerResponse)
				.submittedAt(Instant.now())
				.status(accepted ? MailSubmissionStatus.ACCEPTED : MailSubmissionStatus.REJECTED)
				.recipientResults(Collections.emptyList())
				.retryDisposition(accepted ? MailRetryDisposition.DO_NOT_RETRY : MailRetryDisposition.CALLER_POLICY_REQUIRED)
				.build();
		}
		return buildReceipt(email, MailTransportResult.unknown(null));
	}

	@NotNull
	private static MailSubmissionReceipt buildReceipt(@NotNull final Email email, @NotNull final MailTransportResult transportResult) {
		final Address[] envelope = asInternetAddresses(email.getOverrideReceivers().isEmpty()
				? email.getRecipients() : email.getOverrideReceivers(), UTF_8).toArray(new Address[0]);
		return buildReceipt(email.getId(), envelope, transportResult);
	}

	private static MailSubmissionReceipt buildReceipt(@Nullable final String messageId, final Address[] envelope, final MailTransportResult transportResult) {
		return buildReceiptFromResult(messageId, transportResult.withEnvelopeRecipients(envelope));
	}

	private static MailSubmissionReceipt buildReceiptFromResult(@Nullable final String messageId, final MailTransportResult completeResult) {
		return MailSubmissionReceiptImpl.builder()
			.emailId(messageId)
			.smtpResponse(completeResult.getSmtpResponse().orElse(null))
			.submittedAt(Instant.now())
			.status(completeResult.getStatus())
			.recipientResults(completeResult.getRecipientResults())
			.retryDisposition(completeResult.getRetryDisposition())
			.envelopeId(completeResult.getEnvelopeId())
			.requireTlsUsed(completeResult.isRequireTlsUsed())
			.messageSize(completeResult.getMessageSize())
			.serverMaximumMessageSize(completeResult.getServerMaximumMessageSize())
			.build();
	}

	private static MailSubmissionException buildSubmissionException(@Nullable final String messageId, @Nullable final String subject,
			final MailTransportResult transportResult, final MailSubmissionReceipt receipt) {
		final MessagingException failure = transportResult.getFailure()
				.orElseThrow(() -> new IllegalArgumentException("A failed transport result must retain its MessagingException"));
		final String emailIdentifier = messageId != null ? "ID: '" + messageId + "'" : "Subject: '" + subject + "'";
		return new MailSubmissionException("Failed to submit email [" + emailIdentifier + "], submission status: " + receipt.getStatus(),
				failure, receipt);
	}

	private static <T> T runOnSessionTransport(@NotNull final OperationalConfig configuration, @NotNull final Session session,
			@NotNull final TransportOperation<T> operation)
			throws MessagingException {
		// Logging-only Mailers can test their own connection without joining a live SMTP cluster.
		if (!configuration.isTransportModeLoggingOnly() && ModuleLoader.batchModuleAvailable()) {
			return sendUsingConnectionPool(ModuleLoader.loadBatchModule(), configuration.getClusterKey(), session, true, null,
					MailSendDiagnosticsRecorder.unobserved(), operation);
		}
		boolean operationCompleted = false;
		try (Transport transport = transportFor(session)) {
			TransportConnectionHelper.connectTransport(transport, session);
			final T result = operation.run(transport, session);
			operationCompleted = true;
			return result;
		} catch (MessagingException failure) {
			if (operationCompleted) {
				throw new MailerException(MailFailureKind.CLEANUP,
						"Unable to close the SMTP transport after a successful connection check", failure);
			}
			// Try-with-resources retains any secondary close failure on the original setup failure.
			throw failure;
		} finally {
			LOGGER.trace("closing transport");
		}
	}

	@NotNull
	static Transport transportFor(@NotNull final Session session) throws MessagingException {
		try {
			return session.getTransport();
		} catch (NoSuchProviderException failure) {
			final String protocol = session.getProperty("mail.transport.protocol");
			throw new MessagingException("No Jakarta Mail transport provider is available"
					+ (protocol == null ? "" : " for protocol '" + protocol + "'")
					+ ". Sending requires a Jakarta Mail implementation and a matching MailTransportAdapter. "
					+ "For the supported Angus stack, add org.simplejavamail:angus-mail-provider-module.", failure);
		}
	}

	private static <T> T sendUsingConnectionPool(@NotNull final BatchModule batchModule, @NotNull final UUID clusterKey,
			@NotNull final Session session, final boolean stickySession, @Nullable final MailSendControl control,
			@NotNull final MailSendDiagnosticsRecorder diagnostics, @NotNull final TransportOperation<T> operation) throws MessagingException {
		final LifecycleDelegatingTransport delegatingTransport = batchModule.acquireTransport(clusterKey, session, stickySession, control);
		return sendUsingLease(delegatingTransport, diagnostics, operation);
	}

	private static <T> T sendUsingLease(final LifecycleDelegatingTransport delegatingTransport, final MailSendDiagnosticsRecorder diagnostics,
			final TransportOperation<T> operation) throws MessagingException {
		final T result;
		try {
			result = operation.run(delegatingTransport.getTransport(), delegatingTransport.getSessionUsedToObtainTransport());
		} catch (final Throwable failure) {
			diagnostics.failed();
			diagnostics.startCleanup();
			try {
				if (isTransportCompatibilityFailure(failure)) {
					delegatingTransport.signalTransportUsed();
				} else {
					delegatingTransport.signalTransportFailed();
				}
			} catch (RuntimeException | Error cleanupFailure) {
				failure.addSuppressed(cleanupFailure);
			}
			throw failure;
		}
		diagnostics.startCleanup();
		delegatingTransport.signalTransportUsed();
		return result;
	}

	static boolean isTransportCompatibilityFailure(@NotNull final Throwable failure) {
		return failure instanceof MailSubmissionException
				&& failure.getCause() instanceof MailTransportCompatibilityException;
	}

	private interface TransportOperation<T> {
		T run(Transport transport, Session actualSessionUsed)
				throws MessagingException;
	}
}
