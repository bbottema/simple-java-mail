package org.simplejavamail.api.internal.batchsupport;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

/**
 * The batch module owns this lease. The borrower binds any later email's stop action to it and signals
 * the result of using the transport exactly once at the end of the scope.
 * @hidden
 */
@ApiStatus.Internal
public interface LifecycleDelegatingTransport {
	@NotNull Session getSessionUsedToObtainTransport();
	@NotNull Transport getTransport();
	/** Give the current email the right to stop this lease. Detach it before the following email starts. */
	@NotNull MailSendControl.Registration registerEmailAbort(@NotNull MailSendControl control);
	/** A successful SMTP reply can arrive just as the connection is aborted. */
	boolean isInvalidated();
	void signalTransportUsed();
	void signalTransportFailed();
}
