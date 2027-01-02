package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.jetbrains.annotations.Nullable;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.internal.util.SmtpServiceUnavailableException;
import org.simplejavamail.internal.util.ServerPublicKeyMismatchException;
import org.simplejavamail.internal.util.SmtpAuthenticationAvailabilityException;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.EOFException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.security.cert.CertificateException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Marks a failed usable-connection acquisition while retaining the public MailException contract.
 * Submission and capacity failures must never use this routing evidence.
 */
public final class ConnectionSetupFailure extends MailException {

	private static final long serialVersionUID = 1L;
	private final Kind connectionKind;

	public ConnectionSetupFailure(final Throwable cause) {
		this(cause, causalFailures(cause));
	}

	private ConnectionSetupFailure(final Throwable cause, final Set<Throwable> evidence) {
		super(MailFailureKind.CONNECTION, description(evidence), cause, null);
		connectionKind = classify(evidence);
	}

	private static String description(final Set<Throwable> evidence) {
		if (evidence.stream().anyMatch(ServerPublicKeyMismatchException.class::isInstance)) {
			return ServerPublicKeyMismatchException.DESCRIPTION + " No message was submitted to this destination.";
		}
		return "Couldn't obtain a usable SMTP connection; no message was submitted to this destination.";
	}

	private ConnectionSetupFailure(final ConnectionSetupFailure failure, final MailSubmissionReceipt receipt) {
		super(failure.getKind(), failure.getMessage(), failure.getCause(), receipt);
		connectionKind = failure.connectionKind;
		setStackTrace(failure.getStackTrace());
		for (final Throwable suppressed : failure.getSuppressed()) { addSuppressed(suppressed); }
	}

	/** Retry acquisition can fail after an earlier submission without changing this connection's own failure evidence. */
	ConnectionSetupFailure withSubmissionReceipt(@Nullable final MailSubmissionReceipt receipt) {
		return receipt != null && getSubmissionReceipt().isEmpty() ? new ConnectionSetupFailure(this, receipt) : this;
	}

	boolean allowsFailover(final FailoverPolicy policy) {
		return !hasUnresolvedCleanup() && policyAllowsFailureKind(policy);
	}

	/** Safe under selection locks. Reading a Throwable's cause or suppressed failures can take a provider-owned monitor. */
	boolean policyAllowsFailureKind(final FailoverPolicy policy) {
		switch (connectionKind) {
			case AVAILABILITY:
				return true;
			case AUTHENTICATION:
				return policy.isFailoverOnAuthenticationFailure();
			case CERTIFICATE:
				return policy.isFailoverOnCertificateVerificationFailure();
			case AUTHENTICATION_AND_CERTIFICATE:
				return policy.isFailoverOnAuthenticationFailure() && policy.isFailoverOnCertificateVerificationFailure();
			default:
				return false;
		}
	}

	/** Acquisition wrappers retain disposal failures as suppressed exceptions. Starting another destination must wait for completed cleanup. */
	boolean hasUnresolvedCleanup() {
		return causalFailures(this).stream().anyMatch(failure -> failure.getSuppressed().length != 0);
	}

	String explanation() {
		switch (connectionKind) {
			case AVAILABILITY: return "Connection unavailable";
			case AUTHENTICATION: return "The server rejected authentication";
			case CERTIFICATE: return "Certificate or server identity verification failed";
			case AUTHENTICATION_AND_CERTIFICATE: return "Authentication and certificate or server identity verification failed";
			default: return "Connection setup failed without reliable failover evidence";
		}
	}

	/** Security failures outrank nested I/O symptoms. Jakarta Mail may retain evidence in nextException instead of cause. */
	private static Kind classify(final Set<Throwable> causes) {
		final Set<Throwable> observedOutageWrappers = Collections.newSetFromMap(new IdentityHashMap<>());
		for (final Throwable current : causes) {
			if (current instanceof SmtpAuthenticationAvailabilityException) {
				observedOutageWrappers.add(current.getCause());
			}
		}
		// One provider exception can carry independent restrictions across its cause and next-exception chain.
		boolean authentication = false;
		boolean certificate = false;
		boolean unavailable = false;
		for (Throwable current : causes) {
			if (current instanceof CertificateException || current instanceof SSLPeerUnverifiedException) {
				certificate = true;
			} else if (current instanceof AuthenticationFailedException && !observedOutageWrappers.contains(current)) {
				authentication = true;
			} else if (current instanceof SmtpAuthenticationAvailabilityException || isAvailabilityFailure(current)) {
				unavailable = true;
			}
		}
		if (certificate) {
			return authentication ? Kind.AUTHENTICATION_AND_CERTIFICATE : Kind.CERTIFICATE;
		}
		if (authentication) {
			return Kind.AUTHENTICATION;
		}
		return unavailable ? Kind.AVAILABILITY : Kind.UNKNOWN;
	}

	private static Set<Throwable> causalFailures(final Throwable failure) {
		// Provider exceptions can run application code while we inspect setup or disposal.
		final boolean interrupted = Thread.currentThread().isInterrupted();
		try {
			return collectCauses(failure);
		} finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private static Set<Throwable> collectCauses(final Throwable failure) {
		final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		final ArrayDeque<Throwable> pending = new ArrayDeque<>();
		pending.add(failure);
		while (!pending.isEmpty()) {
			final Throwable current = pending.removeFirst();
			if (!visited.add(current)) {
				continue;
			}
			final Throwable cause = current.getCause();
			if (cause != null) {
				pending.add(cause);
			}
			if (current instanceof MessagingException) {
				final Exception next = ((MessagingException) current).getNextException();
				if (next != null) {
					pending.add(next);
				}
			}
		}
		return visited;
	}

	private static boolean isAvailabilityFailure(final Throwable failure) {
		return failure instanceof UnknownHostException || failure instanceof ConnectException || failure instanceof NoRouteToHostException
				|| failure instanceof SocketTimeoutException || failure instanceof EOFException || failure instanceof SocketException
				|| failure instanceof SmtpServiceUnavailableException;
	}

	/** One representative per kind, bounded independently of the number of attempts or registrations. */
	static final class FailureHistory {
		@Nullable private EnumMap<Kind, ConnectionSetupFailure> failures;
		@Nullable private ConnectionSetupFailure cleanupFailure;

		// A later outage of the same kind must not overwrite an unresolved disposal.
		void recordCleanupFailure(final ConnectionSetupFailure failure) {
			cleanupFailure = failure;
		}

		boolean hasCleanupFailure() {
			return cleanupFailure != null;
		}

		void record(final ConnectionSetupFailure failure) {
			if (failures == null) {
				failures = new EnumMap<>(Kind.class);
			}
			if (failure.connectionKind == Kind.AUTHENTICATION_AND_CERTIFICATE) {
				failures.put(Kind.AUTHENTICATION, failure);
				failures.put(Kind.CERTIFICATE, failure);
			} else {
				failures.put(failure.connectionKind, failure);
			}
		}

		boolean containsKindOf(final ConnectionSetupFailure failure) {
			if (failures == null) {
				return false;
			}
			if (failure.connectionKind == Kind.AUTHENTICATION_AND_CERTIFICATE) {
				return failures.containsKey(Kind.AUTHENTICATION) && failures.containsKey(Kind.CERTIFICATE);
			}
			return failures.containsKey(failure.connectionKind);
		}

		void include(final FailureHistory earlier) {
			if (earlier.cleanupFailure != null) {
				recordCleanupFailure(earlier.cleanupFailure);
			}
			if (earlier.failures != null) {
				earlier.failures.values().forEach(this::record);
			}
		}

		boolean isEmpty() {
			return failures == null;
		}

		/** The caller supplies its own permissions, even when the evidence came from a more permissive route. */
		@Nullable
		ConnectionSetupFailure blockingFailure(@Nullable final FailoverPolicy policy) {
			if (cleanupFailure != null) {
				return cleanupFailure;
			}
			if (failures == null) {
				return null;
			}
			for (ConnectionSetupFailure failure : failures.values()) {
				if (policy == null || !failure.policyAllowsFailureKind(policy)) {
					return failure;
				}
			}
			return null;
		}
	}

	private enum Kind {
		AVAILABILITY,
		AUTHENTICATION,
		CERTIFICATE,
		AUTHENTICATION_AND_CERTIFICATE,
		UNKNOWN
	}
}
