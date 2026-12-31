package org.simplejavamail.mailer.internal.util;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure;
import org.simplejavamail.mailer.internal.MailerException;
import org.simplejavamail.mailer.internal.OAuth2AccessTokenResolver;

/**
	 * Opens Jakarta Mail transports. OAuth2 supplies a token while the selected provider resolves its username because Jakarta Mail's Authenticator cannot provide a refreshed token.
	 *
	 * @see <a href="https://eclipse-ee4j.github.io/angus-mail/OAuth2">Angus Mail OAuth2 support</a>
 */
public class TransportConnectionHelper {

	/** Direct owners bind before connecting or reusing their transport. Adapter discovery is never an SMTP outage. */
	@org.jetbrains.annotations.ApiStatus.Internal
	public static MailSendControl.Registration registerAbort(final Transport transport, final MailSendControl control) {
		try {
			return MailTransportLifecycleResolver.registerAbort(transport, control);
		} catch (RuntimeException | Error failure) {
			throw failure;
		} catch (Throwable unexpected) {
			throw new MailerException(MailFailureKind.CONNECTION,
					"The mail provider failed while setting up cancellation. No new submission was started.", unexpected);
		}
	}

	public static void connectTransport(final Transport transport, final Session session) throws MessagingException {
		final boolean oauth = usesOAuth2Authentication(session);
		final String accessToken = oauth ? OAuth2AccessTokenResolver.resolveAccessToken(session) : null;
		try {
			if (oauth) {
				transport.connect(null, accessToken);
			} else {
				transport.connect();
			}
		} catch (MessagingException | RuntimeException | Error failure) {
			throw failure;
		} catch (Throwable unexpected) {
			// A provider exiting outside its contract supplies no permission to try a different relay.
			throw new MailerException(MailFailureKind.CONNECTION,
					"The mail provider failed while opening a connection. No new submission was started.", unexpected);
		}
	}

	/** Only Jakarta Mail's physical setup failure supplies routing evidence. */
	public static void connectForSending(final Transport transport, final Session session) {
		try {
			connectTransport(transport, session);
		} catch (MessagingException failure) {
			throw new ConnectionSetupFailure(failure);
		}
	}

	private static boolean usesOAuth2Authentication(final Session session) {
		return session.getProperty(TransportStrategy.OAUTH2_TOKEN_PROPERTY) != null
				|| session.getProperties().containsKey(TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY);
	}
}
