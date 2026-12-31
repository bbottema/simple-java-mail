package org.simplejavamail.api.mailer.spi;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailRecipientDisposition;
import org.simplejavamail.api.mailer.MailRecipientResult;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.internal.util.SmtpMailboxes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Provider-neutral result returned by a {@link MailTransportAdapter} after one transport submission call.
 * <p>
 * Recipient arrays are copied on input and output. A failed result retains the original Jakarta Mail exception so the high-level send path can expose
 * it as the cause of a {@link org.simplejavamail.api.mailer.MailSubmissionException}.
 * Structured recipient facts are captured on creation; later changes to caller-owned addresses cannot change them.
 */
public final class MailTransportResult {

	@NotNull private final MailSubmissionStatus status;
	@Nullable private final SmtpServerResponse smtpResponse;
	@Nullable private final String envelopeId;
	private final boolean requireTlsUsed;
	@Nullable private final Long messageSize;
	@Nullable private final Long serverMaximumMessageSize;
	@NotNull private final Address[] acceptedRecipients;
	@NotNull private final Address[] validUnsentRecipients;
	@NotNull private final Address[] invalidRecipients;
	@Nullable private final MessagingException failure;
	@NotNull private final List<MailRecipientResult> recipientResults;
	@NotNull private final MailRetryDisposition retryDisposition;
	// Basic adapter results still need envelope order and unknown recipients, even though their known facts are already frozen.
	private final boolean envelopeRecipientsResolved;

	@NotNull
	private static MailTransportResult fromRecipientGroups(@NotNull final MailSubmissionStatus status,
			@Nullable final SmtpServerResponse smtpResponse,
			@Nullable final Address[] acceptedRecipients,
			@Nullable final Address[] validUnsentRecipients,
			@Nullable final Address[] invalidRecipients,
			@Nullable final MessagingException failure) {
		final List<MailRecipientResult> recipients = new ArrayList<>();
		appendRecipients(recipients, acceptedRecipients, MailRecipientDisposition.ACCEPTED);
		appendRecipients(recipients, validUnsentRecipients, MailRecipientDisposition.VALID_UNSENT);
		appendRecipients(recipients, invalidRecipients, MailRecipientDisposition.INVALID);
		return new MailTransportResult(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients, failure,
				recipients, basicRetryDisposition(status, failure), false, null, false, null, null);
	}

	@NotNull
	private static MailRetryDisposition basicRetryDisposition(final MailSubmissionStatus status, @Nullable final MessagingException failure) {
		if (status == MailSubmissionStatus.ACCEPTED) {
			return MailRetryDisposition.DO_NOT_RETRY;
		}
		return status == MailSubmissionStatus.UNKNOWN && failure != null ? MailRetryDisposition.DUPLICATE_RISK
				: MailRetryDisposition.CALLER_POLICY_REQUIRED;
	}

	private MailTransportResult(@NotNull final MailSubmissionStatus status, @Nullable final SmtpServerResponse smtpResponse,
			@Nullable final Address[] acceptedRecipients, @Nullable final Address[] validUnsentRecipients,
			@Nullable final Address[] invalidRecipients, @Nullable final MessagingException failure,
			@NotNull final List<MailRecipientResult> recipientResults, @NotNull final MailRetryDisposition retryDisposition,
			final boolean envelopeRecipientsResolved, @Nullable final String envelopeId, final boolean requireTlsUsed,
			@Nullable final Long messageSize, @Nullable final Long serverMaximumMessageSize) {
		this.status = requireNonNull(status, "status");
		this.smtpResponse = smtpResponse;
		this.envelopeId = envelopeId;
		this.requireTlsUsed = requireTlsUsed;
		this.messageSize = messageSize;
		this.serverMaximumMessageSize = serverMaximumMessageSize;
		this.acceptedRecipients = copy(acceptedRecipients);
		this.validUnsentRecipients = copy(validUnsentRecipients);
		this.invalidRecipients = copy(invalidRecipients);
		this.failure = failure;
		this.recipientResults = List.copyOf(recipientResults);
		this.retryDisposition = requireNonNull(retryDisposition, "retryDisposition");
		this.envelopeRecipientsResolved = envelopeRecipientsResolved;
	}

	/**
	 * Adds immutable, ordered recipient facts and conservative advice to this result. Adapters must classify the same
	 * recipients as the compatibility arrays and include every envelope recipient, using UNKNOWN for unavailable facts.
	 * RCPT replies describe their commands, independently of final message acceptance.
	 */
	@NotNull
	public MailTransportResult withRecipientResults(@NotNull final List<MailRecipientResult> recipients,
			@NotNull final MailRetryDisposition retryDisposition) {
		return new MailTransportResult(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients,
				failure, requireNonNull(recipients, "recipients"), retryDisposition, true, envelopeId, requireTlsUsed, messageSize, serverMaximumMessageSize);
	}

	/**
	 * Records the unencoded ENVID used for this transport submission. Leave it absent when no identifier was supplied to the transport,
	 * including unsupported DSN, preparation failure and unreported raw MAIL extensions. This does not assert server acceptance or later delivery.
	 *
	 * @param envelopeId The effective unencoded identifier, or {@code null} when absent.
	 * @return An immutable copy retaining all submission and recipient facts, with the supplied identifier.
	 */
	@NotNull
	public MailTransportResult withEnvelopeId(@Nullable final String envelopeId) {
		return new MailTransportResult(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients,
				failure, recipientResults, retryDisposition, envelopeRecipientsResolved, envelopeId, requireTlsUsed, messageSize, serverMaximumMessageSize);
	}

	/**
	 * Records whether this submission actually supplied RFC 8689 REQUIRETLS to MAIL FROM. This is a first-hop transport fact,
	 * not proof that the server accepted the message or that later relays complied.
	 *
	 * @param requireTlsUsed Whether the adapter issued MAIL FROM with REQUIRETLS.
	 * @return An immutable copy retaining all other submission facts.
	 */
	@NotNull
	public MailTransportResult withRequireTlsUsed(final boolean requireTlsUsed) {
		return new MailTransportResult(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients,
				failure, recipientResults, retryDisposition, envelopeRecipientsResolved, envelopeId, requireTlsUsed, messageSize, serverMaximumMessageSize);
	}

	/**
	 * Retains reliable size facts even when an attempt fails before submission. Do not substitute a rehearsal size, an estimate,
	 * a partial count or a limit discovered on a different connection. This method does not assert that SIZE was declared or mail accepted.
	 * <p>
	 * Adapters must turn unusable server limits into {@code null} before calling this method. Missing, malformed, negative, zero,
	 * overflowing or contradictory limits are unknown; an unusable advertisement alone must not fail the send. This method checks the
	 * adapter's supplied facts, not raw server replies.
	 *
	 * @param messageSize Complete prepared SMTP content size in bytes, or {@code null} when unavailable.
	 * @param serverMaximumMessageSize Positive advertised fixed maximum in bytes, or {@code null} when unavailable.
	 * @return An immutable copy retaining all other transport and recipient facts.
	 * @throws IllegalArgumentException If the adapter supplies a negative message size or a zero or negative server maximum instead of {@code null}.
	 * @see org.simplejavamail.api.mailer.MailSubmissionReceipt#getMessageSize()
	 * @see org.simplejavamail.api.mailer.MailSubmissionReceipt#getServerMaximumMessageSize()
	 */
	@NotNull
	public MailTransportResult withMessageSizeFacts(@Nullable final Long messageSize, @Nullable final Long serverMaximumMessageSize) {
		if ((messageSize != null && messageSize < 0) || (serverMaximumMessageSize != null && serverMaximumMessageSize <= 0)) {
			throw new IllegalArgumentException("Message size must be non-negative and the server maximum must be positive; use null for unknown sizes.");
		}
		return new MailTransportResult(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients,
				failure, recipientResults, retryDisposition, envelopeRecipientsResolved, envelopeId, requireTlsUsed, messageSize, serverMaximumMessageSize);
	}

	/** @see org.simplejavamail.api.mailer.MailSubmissionReceipt#getMessageSize() */
	@Nullable
	public Long getMessageSize() {
		return messageSize;
	}

	/** @see org.simplejavamail.api.mailer.MailSubmissionReceipt#getServerMaximumMessageSize() */
	@Nullable
	public Long getServerMaximumMessageSize() {
		return serverMaximumMessageSize;
	}

	/** @return Whether RFC 8689 REQUIRETLS was actually supplied to MAIL FROM. */
	public boolean isRequireTlsUsed() {
		return requireTlsUsed;
	}

	/** @return The unencoded identifier used for this submission, or {@code null} when none was used or reported. */
	@Nullable
	public String getEnvelopeId() {
		return envelopeId;
	}

	/**
	 * Completes legacy adapter results in original envelope order. Existing detailed snapshots are retained unchanged;
	 * missing SMTP details remain absent. Duplicate mailbox occurrences are matched individually.
	 */
	@NotNull
	public MailTransportResult withEnvelopeRecipients(@NotNull final Address[] envelopeRecipients) {
		return envelopeRecipientsResolved ? this : withRecipientResults(describeEnvelopeRecipients(envelopeRecipients), retryDisposition);
	}

	@NotNull
	private List<MailRecipientResult> describeEnvelopeRecipients(@NotNull final Address[] envelopeRecipients) {
		final List<MailRecipientResult> remaining = new ArrayList<>(recipientResults);
		final List<MailRecipientResult> results = new ArrayList<>();
		for (final Address address : reportedMailboxes(envelopeRecipients)) {
			results.add(describeRecipient(address, consumeRecipientDisposition(remaining, address)));
		}
		return results;
	}

	@NotNull
	private static MailRecipientDisposition consumeRecipientDisposition(final List<MailRecipientResult> recipients, final Address address) {
		final String mailbox = address instanceof InternetAddress ? ((InternetAddress) address).getAddress() : address.toString();
		for (int index = 0; index < recipients.size(); index++) {
			final MailRecipientResult candidate = recipients.get(index);
			if (Objects.equals(mailbox, Objects.requireNonNullElse(candidate.getEnvelopeAddress(), candidate.getOriginalAddress()))) {
				return recipients.remove(index).getDisposition();
			}
		}
		return MailRecipientDisposition.UNKNOWN;
	}

	private static void appendRecipients(final List<MailRecipientResult> recipients, @Nullable final Address[] addresses,
			final MailRecipientDisposition disposition) {
		if (addresses != null) {
			for (final Address address : reportedMailboxes(addresses)) {
				recipients.add(describeRecipient(address, disposition));
			}
		}
	}

	/** Match basic provider evidence and intended recipients at the same mailbox granularity.
	 * Never let an unparseable provider address replace the original submission result. */
	private static Address[] reportedMailboxes(final Address[] addresses) {
		try {
			return SmtpMailboxes.expand(addresses);
		} catch (AddressException malformed) {
			return addresses;
		}
	}

	@NotNull
	private static MailRecipientResult describeRecipient(final Address address, final MailRecipientDisposition disposition) {
		return new MailRecipientResult(address.toString(), address instanceof InternetAddress
				? ((InternetAddress) address).getAddress() : null, disposition, null, null);
	}

	/** @return Immutable recipient facts, in envelope order when the adapter or caller supplied that envelope. */
	@NotNull
	public List<MailRecipientResult> getRecipientResults() {
		return recipientResults;
	}

	/** @return Advice based only on this attempt's facts; adapters never retry automatically. */
	@NotNull
	public MailRetryDisposition getRetryDisposition() {
		return retryDisposition;
	}

	/**
	 * Records a transport call that returned normally and accepted every submitted recipient.
	 * The recipient array is copied so adapters may safely reuse their own transport data.
	 */
	@NotNull
	public static MailTransportResult accepted(@NotNull final Address[] acceptedRecipients,
			@Nullable final SmtpServerResponse smtpResponse) {
		return fromRecipientGroups(MailSubmissionStatus.ACCEPTED, smtpResponse,
				requireNonNull(acceptedRecipients, "acceptedRecipients"), null, null, null);
	}

	/**
	 * Records a transport call that returned normally but cannot report server acceptance, such as an adapter around an opaque external service.
	 */
	@NotNull
	public static MailTransportResult unknown(@Nullable final SmtpServerResponse smtpResponse) {
		return fromRecipientGroups(MailSubmissionStatus.UNKNOWN, smtpResponse, null, null, null, null);
	}

	/**
	 * Records a failed transport call, deriving recipient groups from the first {@link SendFailedException} in the standard
	 * {@link MessagingException#getNextException() next-exception chain}, including the supplied failure itself.
	 * Retains the original outer failure and snapshots the discovered recipient facts. Cycles end the search;
	 * separate Java cause chains are not followed.
	 */
	@NotNull
	public static MailTransportResult failed(@NotNull final MessagingException failure,
			@Nullable final SmtpServerResponse smtpResponse) {
		final SendFailedException sendFailedException = findSendFailedException(requireNonNull(failure, "failure"));
		return sendFailedException == null
				? failed(failure, smtpResponse, null, null, null)
				: failed(failure, smtpResponse, sendFailedException.getValidSentAddresses(),
						sendFailedException.getValidUnsentAddresses(), sendFailedException.getInvalidAddresses());
	}

	/**
	 * Records a failed transport call with explicitly classified recipient groups.
	 * Accepted recipients produce {@link MailSubmissionStatus#PARTIALLY_ACCEPTED}; known unsent or invalid recipients, or an actual 4xx/5xx SMTP reply,
	 * produce {@link MailSubmissionStatus#REJECTED}. Intermediate, missing and unusable reply codes do not establish rejection.
	 * Without recipient or negative-reply facts the outcome remains {@link MailSubmissionStatus#UNKNOWN}, with conservative duplicate-risk advice.
	 * The supplied response is retained unchanged for inspection, regardless of its reply code.
	 */
	@NotNull
	public static MailTransportResult failed(@NotNull final MessagingException failure,
			@Nullable final SmtpServerResponse smtpResponse,
			@Nullable final Address[] acceptedRecipients,
			@Nullable final Address[] validUnsentRecipients,
			@Nullable final Address[] invalidRecipients) {
		final MailSubmissionStatus status = determineFailureStatus(
				smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients);
		return fromRecipientGroups(status, smtpResponse, acceptedRecipients, validUnsentRecipients, invalidRecipients,
				requireNonNull(failure, "failure"));
	}

	/**
	 * Records a failed transport call for which final server acceptance is unknown, while retaining recipient facts that remain certain.
	 * <p>
	 * This is appropriate when the transport loses the final submission response after transferring message data. Recipients whose acceptance is
	 * ambiguous must not be included in either recipient array.
	 */
	@NotNull
	public static MailTransportResult failedWithUnknownAcceptance(@NotNull final MessagingException failure,
			@Nullable final Address[] knownValidUnsentRecipients,
			@Nullable final Address[] knownInvalidRecipients) {
		return fromRecipientGroups(MailSubmissionStatus.UNKNOWN, null, null,
				knownValidUnsentRecipients, knownInvalidRecipients, requireNonNull(failure, "failure"));
	}

	@NotNull
	private static MailSubmissionStatus determineFailureStatus(@Nullable final SmtpServerResponse smtpResponse,
			@Nullable final Address[] acceptedRecipients,
			@Nullable final Address[] validUnsentRecipients,
			@Nullable final Address[] invalidRecipients) {
		if (hasRecipients(acceptedRecipients)) {
			return MailSubmissionStatus.PARTIALLY_ACCEPTED;
		}
		if (hasRecipients(validUnsentRecipients) || hasRecipients(invalidRecipients)
				|| smtpResponse != null && smtpResponse.getReturnCode() >= 400 && smtpResponse.getReturnCode() < 600) {
			return MailSubmissionStatus.REJECTED;
		}
		return MailSubmissionStatus.UNKNOWN;
	}

	private static boolean hasRecipients(@Nullable final Address[] recipients) {
		return recipients != null && recipients.length > 0;
	}

	@Nullable
	private static SendFailedException findSendFailedException(@NotNull final MessagingException failure) {
		final Set<MessagingException> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		Exception current = failure;
		while (current instanceof MessagingException && visited.add((MessagingException) current)) {
			if (current instanceof SendFailedException) {
				return (SendFailedException) current;
			}
			current = ((MessagingException) current).getNextException();
		}
		return null;
	}

	@NotNull
	private static Address[] copy(@Nullable final Address[] addresses) {
		return addresses == null ? new Address[0] : addresses.clone();
	}

	/**
	 * @return The provider-neutral acceptance status for this attempt.
	 */
	@NotNull
	public MailSubmissionStatus getStatus() {
		return status;
	}

	/**
	 * @return The response captured during this attempt, if the provider exposed one.
	 */
	@NotNull
	public Optional<SmtpServerResponse> getSmtpResponse() {
		return Optional.ofNullable(smtpResponse);
	}

	/**
	 * @return A defensive copy of recipients known to have been accepted.
	 */
	@NotNull
	public Address[] getAcceptedRecipients() {
		return acceptedRecipients.clone();
	}

	/**
	 * @return A defensive copy of valid recipients that were not submitted.
	 */
	@NotNull
	public Address[] getValidUnsentRecipients() {
		return validUnsentRecipients.clone();
	}

	/**
	 * @return A defensive copy of recipients rejected as invalid.
	 */
	@NotNull
	public Address[] getInvalidRecipients() {
		return invalidRecipients.clone();
	}

	/**
	 * @return The original Jakarta Mail failure, or empty when the transport call returned normally.
	 */
	@NotNull
	public Optional<MessagingException> getFailure() {
		return Optional.ofNullable(failure);
	}

	/**
	 * @return {@code true} when the transport call returned normally. An {@link MailSubmissionStatus#UNKNOWN} result can still be successful.
	 */
	public boolean isSuccessful() {
		return failure == null;
	}
}
