package org.simplejavamail.api.integration;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;

/** Hands a composed email to an application-provided save function. The application decides what to store and when it is committed. */
@FunctionalInterface
public interface MailJobProducer<T> {

	/**
	 * Calls the application's save function on the calling thread. It returns the supplied value directly, including an acknowledgement stage,
	 * and propagates an exception thrown by that function. The worker's later SMTP result belongs to its separate operation.
	 *
	 * @param email The composed email to hand to the save function.
	 * @return The save function's result, or {@code null} if the function returns null or has no result.
	 */
	@Nullable T enqueue(@NotNull Email email);
}
