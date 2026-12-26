package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

/** One logical send owns these facts, even when nobody asked for timing or progress. */
final class SubmissionEvidence {
	// Lookup can fail with somebody else's receipt. Only the provider entry hook
	// can move this attempt past lookup and retire the previous refusal.
	private enum Phase { LOOKUP, INVOKED, SETTLED }

	private Phase phase = Phase.LOOKUP;
	private int invocations;
	@Nullable private MailSubmissionReceipt latest;
	@Nullable private MailSubmissionException refusal;

	void beginLookup() {
		phase = Phase.LOOKUP;
	}

	boolean enteredProvider() {
		return phase != Phase.LOOKUP;
	}

	void providerInvoked() {
		// A refused submission still explains a stopped retry until the next provider actually takes over.
		invocations++;
		phase = Phase.INVOKED;
		latest = null;
		refusal = null;
	}

	int invocationCount() {
		return invocations;
	}

	void refused(final MailSubmissionException failure) {
		refusal = failure;
		capture(failure.getSubmissionReceipt().orElseThrow());
	}

	@Nullable MailSubmissionException lastRefusal() {
		return refusal;
	}

	@Nullable MailSubmissionReceipt receipt() {
		return latest;
	}

	void capture(final MailSubmissionReceipt receipt) {
		// A local refusal can also produce a receipt, without starting an invocation.
		if (enteredProvider()) {
			phase = Phase.SETTLED;
		}
		latest = receipt;
	}

	/** Return only a receipt contributed by this exceptional invocation, never an earlier refusal. */
	@Nullable MailSubmissionReceipt providerFailed(final Throwable failure) {
		// Adapter discovery can throw an exception from an unrelated send. Only the provider that
		// actually entered this invocation can supply a receipt through its exception.
		if (phase != Phase.INVOKED) {
			return null;
		}
		phase = Phase.SETTLED;
		latest = failure instanceof MailException ? ((MailException) failure).getSubmissionReceipt().orElse(null) : null;
		return latest;
	}

	/** The stop can arrive while a retry waits for execution or while it is selecting an adapter. */
	static RuntimeException retainRefusalOnStop(final RuntimeException failure, @Nullable final RuntimeException refusal,
			final MailSendControl control) {
		if (!(failure instanceof MailSendCancelledException) && !(failure instanceof MailSendTimeoutException)) {
			return failure;
		}
		if (refusal == null || ((MailSendException) failure).getSubmissionReceipt().isPresent() || !control.isStopRequested()) {
			return failure;
		}
		// The stopped attempt may already have released its transport. Preserve any failure from that cleanup.
		final RuntimeException stopped = control.stoppedFailure(refusal);
		// The refusal supplies the receipt. A separate failure while reacquiring still explains why the retry stopped.
		if (failure.getCause() != null && failure.getCause() != refusal) {
			stopped.addSuppressed(failure.getCause());
		}
		for (Throwable secondary : failure.getSuppressed()) {
			stopped.addSuppressed(secondary);
		}
		return stopped;
	}

	void clear() {
		latest = null;
		refusal = null;
		invocations = 0;
		phase = Phase.LOOKUP;
	}
}
