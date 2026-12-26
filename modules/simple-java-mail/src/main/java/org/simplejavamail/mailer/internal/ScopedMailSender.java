package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSender;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;

/** Guards callback-owned connection access without holding a monitor during sending or application code. */
final class ScopedMailSender implements MailSender {

	private final Thread callbackThread = Thread.currentThread();
	// Only the callback thread can use or retire the delegate. An escaped sender must not retain the route.
	@Nullable private MailSender delegate;

	ScopedMailSender(final MailSender delegate) {
		this.delegate = delegate;
	}

	/** @see MailSender#sendMail(Email) */
	@Override
	public MailSubmissionReceipt sendMail(final Email email) {
		verifyCallbackThread();
		if (delegate == null) {
			throw new IllegalStateException("This withOpenConnection callback has ended, so its sender can no longer be used. "
					+ "Send through the Mailer or open a new withOpenConnection callback instead.");
		}
		return delegate.sendMail(email);
	}

	private void verifyCallbackThread() {
		if (Thread.currentThread() != callbackThread) {
			throw new IllegalStateException("Use the withOpenConnection sender only on the thread running its callback. "
					+ "Don't hand it to another thread; use mailer.async().sendMail(email) for independent asynchronous sends instead.");
		}
	}

	void endCallback() {
		verifyCallbackThread();
		delegate = null;
	}
}
