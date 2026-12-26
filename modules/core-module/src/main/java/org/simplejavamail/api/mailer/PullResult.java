package org.simplejavamail.api.mailer;

/**
 * Tell the Mailer when to ask your handler for another job. Follow the {@link MailSend} returned by
 * the send itself to decide what happened to the email.
 * <p>
 * Say four callbacks compete for three invoices. The fourth finds the outbox empty and returns
 * {@link #WAIT_FOR_WORK}. The other three can finish, but their {@link #CONTINUE} results cannot
 * restart the handler. A newer {@link CapacityRegistration#wakeUp() wake-up} takes precedence over
 * all four results.
 * <p>
 * If a single-job handler throws a runtime exception, the Mailer logs it and waits for a wake-up.
 * Any email the handler already submitted continues sending.
 */
public enum PullResult {
	/**
	 * Use this after taking a job. The Mailer can invite you again as soon as capacity and callback
	 * parallelism allow, even while the previous email is still being sent.
	 */
	CONTINUE,
	/** Use this when the queue is empty. Call {@link CapacityRegistration#wakeUp()} when work arrives. */
	WAIT_FOR_WORK
}
