package org.simplejavamail.api.mailer.config;

import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.simplejavamail.internal.util.PropertyDiagnosticText;

import java.util.Properties;

import static java.lang.String.format;

/**
 * Defines the various types of transport protocols and implements respective properties so that a {@link Session} may be configured using a
 * <code>TransportStrategy</code> implementation.
 */
public enum TransportStrategy {

	/**
	 * SMTP with an optional STARTTLS upgrade. This is the default strategy, including when a username and password are supplied.
	 * <p>
	 * With the default opportunistic-TLS setting, the connection upgrades to TLS when the server advertises STARTTLS. If STARTTLS is absent,
	 * the connection may continue without encryption, including password authentication. Supplying credentials does not make TLS mandatory.
	 * <p>
	 * When TLS is used, normal Mailer configuration enables certificate-chain and server-identity checks unless the caller configures an
	 * explicit exception. A refused STARTTLS command or a failed TLS handshake or certificate check fails the connection; it does not trigger
	 * a retry without TLS. Disabling the optional upgrade explicitly through
	 * {@link org.simplejavamail.api.mailer.config.TlsConfig.Builder#withOpportunisticTLS(boolean)} is a separate configuration choice.
	 * <p>
	 * An active network attacker can suppress the STARTTLS advertisement before those checks begin. Choose {@link #SMTP_TLS} or {@link #SMTPS}
	 * when encryption is required. Caller-owned Sessions and custom transports retain their own security configuration.
	 * <p>
	 * Implementation notes:
	 * <ul>
	 *     <li>The transport protocol is explicitly set to {@code smtp}.</li>
	 *     <li>Only {@code mail.smtp} properties are set.</li>
	 *     <li>STARTTLS is enabled by setting {@code mail.smtp.starttls.enable} to {@code true}.</li>
	 *     <li>STARTTLS plaintext fallback is enabled by setting {@code mail.smtp.starttls.required} to {@code false}.</li>
     * </ul>
	 */
	SMTP {

		/**
		 * When no server port has been configured either through property or by builder api (Java / CLI),
		 * port <code>{@value}</code> will be used.
		 */
		private static final int DEFAULT_SMTP_PORT = 25;

		/**
		 * @see TransportStrategy#SMTP
		 */
		@Override
		public Properties generateProperties() {
			final Properties props = super.generateProperties();
			props.put("mail.transport.protocol", "smtp");
			props.put("mail.smtp.starttls.enable", "true");
			props.put("mail.smtp.starttls.required", "false");
			return props;
		}

		/**
		 * @return "mail.smtp.host"
		 */
		@Override
		public String propertyNameHost() {
			return "mail.smtp.host";
		}

		/**
		 * @return "mail.smtp.port"
		 */
		@Override
		public String propertyNamePort() {
			return "mail.smtp.port";
		}

		/**
		 * @return "mail.smtp.user"
		 */
		@Override
		public String propertyNameUsername() {
			return "mail.smtp.user";
		}

		/**
		 * @return "mail.smtp.auth"
		 */
		@Override
		public String propertyNameAuthenticate() {
			return "mail.smtp.auth";
		}
		
		/**
		 * @return "mail.smtp.socks.host"
		 */
		@Override
		public String propertyNameSocksHost() {
			return "mail.smtp.socks.host";
		}
		
		/**
		 * @return "mail.smtp.socks.port"
		 */
		@Override
		public String propertyNameSocksPort() {
			return "mail.smtp.socks.port";
		}

		/**
		 * @return "mail.smtp.localaddress"
		 */
		@Override
		public String propertyNameLocalAddress() {
			return "mail.smtp.localaddress";
		}

		/**
		 * @return "mail.smtp.localport"
		 */
		@Override
		public String propertyNameLocalPort() {
			return "mail.smtp.localport";
		}

		/**
		 * @return "mail.smtp.localhost"
		 */
		@Override
		public String propertyNameLocalHost() {
			return "mail.smtp.localhost";
		}
		
		/**
		 * @return "mail.smtp.connectiontimeout"
		 */
		@Override
		public String propertyNameConnectionTimeout() {
			return "mail.smtp.connectiontimeout";
		}
		
		/**
		 * @return "mail.smtp.timeout"
		 */
		@Override
		public String propertyNameTimeout() {
			return "mail.smtp.timeout";
		}

		/**
		 * @return "mail.smtp.writetimeout"
		 */
		@Override
		public String propertyNameWriteTimeout() {
			return "mail.smtp.writetimeout";
		}
		
		/**
		 * @return "mail.smtp.from"
		 */
		@Override
		public String propertyNameEnvelopeFrom() {
			return "mail.smtp.from";
		}
		
		/**
		 * @return "mail.smtp.ssl.trust"
		 */
		@Override
		public String propertyNameSSLTrust() {
			return "mail.smtp.ssl.trust";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory"
		 */
		@Override
		public String propertyNameSSLSocketFactory() {
			return "mail.smtp.ssl.socketFactory";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory.class"
		 */
		@Override
		public String propertyNameSSLSocketFactoryClass() {
			return "mail.smtp.ssl.socketFactory.class";
		}
		
		/**
		 * @return "mail.smtp.ssl.checkserveridentity", which is only relevant for SMTP + opportunistic TLS
		 */
		@Override
		public String propertyNameCheckServerIdentity() {
			return "mail.smtp.ssl.checkserveridentity";
		}

		/**
		 * @return {@value org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_PORT}
		 * @see org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_PORT
		 */
		@Override
		public int getDefaultServerPort() {
			return DEFAULT_SMTP_PORT;
		}
	},
	/**
	 * SMTP entirely encapsulated by TLS. Commonly known as SMTPS.
	 * <p>
	 * Strict validation of server certificates is enabled. Server certificates must be issued 1) by a certificate
	 * authority in the system trust store; and 2) to a subject matching the identity of the remote SMTP server.
	 * <p>
	 * Implementation notes:
	 * <ul>
	 *     <li>The transport protocol is explicitly set to {@code smtps}.</li>
	 *     <li>Only {@code mail.smtps} properties are set.</li>
	 *     <li>
	 * {@code mail.smtps.quitwait} is set to {@code false} to get rid of a strange SSLException:
	 * <pre>
	 * jakarta.mail.MessagingException: Exception reading response;
	 * nested exception is:
	 * 	javax.net.ssl.SSLException: Unsupported record version Unknown-50.49
	 * (..)</pre>
	 * <blockquote>The mail is sent but the exception is unwanted. The property <em>quitwait</em> means If set to false, the QUIT command is sent and
	 * the connection is immediately closed. If set to true (the default), causes the transport to wait for the response to the QUIT
	 * command</blockquote><br> <strong>- <a href="http://www.rgagnon.com/javadetails/java-0570.html">source</a></strong>
	 *     </li>
	 * </ul>
	 */
	SMTPS {

		/**
		 * When no server port has been configured either through property or by builder api (Java / CLI),
		 * port <code>{@value}</code> will be used.
		 */
		private static final int DEFAULT_SMTPS_PORT = 465;

		/**
		 * @see TransportStrategy#SMTPS
		 */
		@Override
		public Properties generateProperties() {
			final Properties properties = super.generateProperties();
			properties.put("mail.transport.protocol", "smtps");
			properties.put("mail.smtps.quitwait", "false");
			return properties;
		}

		/**
		 * @return "mail.smtps.host"
		 */
		@Override
		public String propertyNameHost() {
			return "mail.smtps.host";
		}

		/**
		 * @return "mail.smtps.port"
		 */
		@Override
		public String propertyNamePort() {
			return "mail.smtps.port";
		}

		/**
		 * @return "mail.smtps.user"
		 */
		@Override
		public String propertyNameUsername() {
			return "mail.smtps.user";
		}

		/**
		 * @return "mail.smtps.auth"
		 */
		@Override
		public String propertyNameAuthenticate() {
			return "mail.smtps.auth";
		}
		
		/**
		 * @return "mail.smtps.socks.host"
		 */
		@Override
		public String propertyNameSocksHost() {
			return "mail.smtps.socks.host";
		}
		
		/**
		 * @return "mail.smtps.socks.port"
		 */
		@Override
		public String propertyNameSocksPort() {
			return "mail.smtps.socks.port";
		}

		/**
		 * @return "mail.smtps.localaddress"
		 */
		@Override
		public String propertyNameLocalAddress() {
			return "mail.smtps.localaddress";
		}

		/**
		 * @return "mail.smtps.localport"
		 */
		@Override
		public String propertyNameLocalPort() {
			return "mail.smtps.localport";
		}

		/**
		 * @return "mail.smtps.localhost"
		 */
		@Override
		public String propertyNameLocalHost() {
			return "mail.smtps.localhost";
		}
		
		/**
		 * @return "mail.smtps.connectiontimeout"
		 */
		@Override
		public String propertyNameConnectionTimeout() {
			return "mail.smtps.connectiontimeout";
		}
		
		/**
		 * @return "mail.smtps.timeout"
		 */
		@Override
		public String propertyNameTimeout() {
			return "mail.smtps.timeout";
		}

		/**
		 * @return "mail.smtps.writetimeout"
		 */
		@Override
		public String propertyNameWriteTimeout() {
			return "mail.smtps.writetimeout";
		}
		
		/**
		 * @return "mail.smtps.from"
		 */
		@Override
		public String propertyNameEnvelopeFrom() {
			return "mail.smtps.from";
		}
		
		/**
		 * @return "mail.smtps.ssl.trust"
		 */
		@Override
		public String propertyNameSSLTrust() {
			return "mail.smtps.ssl.trust";
		}

		/**
		 * @return "mail.smtps.ssl.socketFactory"
		 */
		@Override
		public String propertyNameSSLSocketFactory() {
			return "mail.smtps.ssl.socketFactory";
		}

		/**
		 * @return "mail.smtps.ssl.socketFactory.class"
		 */
		@Override
		public String propertyNameSSLSocketFactoryClass() {
			return "mail.smtps.ssl.socketFactory.class";
		}

		/**
		 * @return {@value org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTPS_PORT}
		 * @see org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTPS_PORT
		 */
		@Override
		public int getDefaultServerPort() {
			return DEFAULT_SMTPS_PORT;
		}

		/**
		 * @return "mail.smtps.ssl.checkserveridentity"
		 */
		@Override
		public String propertyNameCheckServerIdentity() {
			return "mail.smtps.ssl.checkserveridentity";
		}
	},
	/**
	 * Plaintext SMTP with a mandatory, authenticated STARTTLS upgrade.
	 * <p>
	 * Strict validation of server certificates is enabled. Server certificates must be issued 1) by a certificate
	 * authority in the system trust store; and 2) to a subject matching the identity of the remote SMTP server.
	 * <p>
	 * Implementation notes:
	 * <ul>
	 *     <li>The transport protocol is explicitly set to {@code smtp}.</li>
	 *     <li>Only {@code mail.smtp} properties are set.</li>
	 *     <li>STARTTLS is enabled by setting {@code mail.smtp.starttls.enable} to {@code true}.</li>
	 *     <li>STARTTLS plaintext fallback is disabled by setting {@code mail.smtp.starttls.required} to {@code true}.</li>
	 * </ul>
	 */
	SMTP_TLS {

		/**
		 * When no server port has been configured either through property or by builder api (Java / CLI),
		 * port <code>{@value}</code> will be used.
		 */
		private static final int DEFAULT_SMTP_TLS_PORT = 587;

		/**
		 * @see TransportStrategy#SMTP_TLS
		 */
		@Override
		public Properties generateProperties() {
			final Properties props = super.generateProperties();
			props.put("mail.transport.protocol", "smtp");
			props.put("mail.smtp.starttls.enable", "true");
			props.put("mail.smtp.starttls.required", "true");
			return props;
		}

		/**
		 * @return "mail.smtp.host"
		 */
		@Override
		public String propertyNameHost() {
			return "mail.smtp.host";
		}

		/**
		 * @return "mail.smtp.port"
		 */
		@Override
		public String propertyNamePort() {
			return "mail.smtp.port";
		}

		/**
		 * @return "mail.smtp.user"
		 */
		@Override
		public String propertyNameUsername() {
			return "mail.smtp.user";
		}

		/**
		 * @return "mail.smtp.auth"
		 */
		@Override
		public String propertyNameAuthenticate() {
			return "mail.smtp.auth";
		}

		/**
		 * @return "mail.smtp.socks.host"
		 */
		@Override
		public String propertyNameSocksHost() {
			return "mail.smtp.socks.host";
		}

		/**
		 * @return "mail.smtp.socks.port"
		 */
		@Override
		public String propertyNameSocksPort() {
			return "mail.smtp.socks.port";
		}

		/**
		 * @return "mail.smtp.localaddress"
		 */
		@Override
		public String propertyNameLocalAddress() {
			return "mail.smtp.localaddress";
		}

		/**
		 * @return "mail.smtp.localport"
		 */
		@Override
		public String propertyNameLocalPort() {
			return "mail.smtp.localport";
		}

		/**
		 * @return "mail.smtp.localhost"
		 */
		@Override
		public String propertyNameLocalHost() {
			return "mail.smtp.localhost";
		}

		/**
		 * @return "mail.smtp.connectiontimeout"
		 */
		@Override
		public String propertyNameConnectionTimeout() {
			return "mail.smtp.connectiontimeout";
		}

		/**
		 * @return "mail.smtp.timeout"
		 */
		@Override
		public String propertyNameTimeout() {
			return "mail.smtp.timeout";
		}

		/**
		 * @return "mail.smtp.writetimeout"
		 */
		@Override
		public String propertyNameWriteTimeout() {
			return "mail.smtp.writetimeout";
		}

		/**
		 * @return "mail.smtp.from"
		 */
		@Override
		public String propertyNameEnvelopeFrom() {
			return "mail.smtp.from";
		}

		/**
		 * @return "mail.smtp.ssl.trust"
		 */
		@Override
		public String propertyNameSSLTrust() {
			return "mail.smtp.ssl.trust";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory"
		 */
		@Override
		public String propertyNameSSLSocketFactory() {
			return "mail.smtp.ssl.socketFactory";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory.class"
		 */
		@Override
		public String propertyNameSSLSocketFactoryClass() {
			return "mail.smtp.ssl.socketFactory.class";
		}

		/**
		 * @return {@value org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_TLS_PORT}
		 * @see org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_TLS_PORT
		 */
		@Override
		public int getDefaultServerPort() {
			return DEFAULT_SMTP_TLS_PORT;
		}

		/**
		 * @return "mail.smtp.ssl.checkserveridentity"
		 */
		@Override
		public String propertyNameCheckServerIdentity() {
			return "mail.smtp.ssl.checkserveridentity";
		}
	},

	/**
	 * XOAUTH2 authentication after a mandatory STARTTLS upgrade, using port 587 when no port is configured.
	 * Certificate-chain and server-identity checks follow the same defaults as {@link #SMTP_TLS}.
	 * Supply a fixed access token as the SMTP password or register an {@link OAuth2AccessTokenProvider};
	 * configuring both is rejected. The application owns token acquisition, caching and refresh.
	 * Choose {@link #SMTPS_OAUTH2} for OAuth2 over implicit TLS instead.
	 */
	SMTP_OAUTH2 {

		/**
		 * When no server port has been configured either through property or by builder api (Java / CLI),
		 * port <code>{@value}</code> will be used.
		 */
		private static final int DEFAULT_SMTP_OAUTH_PORT = 587;

		/**
		 * @see TransportStrategy#SMTP_OAUTH2
		 * @see <a href="https://javaee.github.io/javamail/OAuth2">https://javaee.github.io/javamail/OAuth2</a>
		 */
		@Override
		public Properties generateProperties() {
			final Properties props = super.generateProperties();
			props.put("mail.transport.protocol", "smtp");
			props.put("mail.smtp.starttls.enable", "true");
			props.put("mail.smtp.starttls.required", "true");

			props.put("mail.smtp.auth.mechanisms", "XOAUTH2");
			return props;
		}

		/**
		 * @return "mail.smtp.host"
		 */
		@Override
		public String propertyNameHost() {
			return "mail.smtp.host";
		}

		/**
		 * @return "mail.smtp.port"
		 */
		@Override
		public String propertyNamePort() {
			return "mail.smtp.port";
		}

		/**
		 * @return "mail.smtp.user"
		 */
		@Override
		public String propertyNameUsername() {
			return "mail.smtp.user";
		}

		/**
		 * @return "mail.smtp.auth"
		 */
		@Override
		public String propertyNameAuthenticate() {
			return "mail.smtp.auth";
		}

		/**
		 * @return "mail.smtp.socks.host"
		 */
		@Override
		public String propertyNameSocksHost() {
			return "mail.smtp.socks.host";
		}

		/**
		 * @return "mail.smtp.socks.port"
		 */
		@Override
		public String propertyNameSocksPort() {
			return "mail.smtp.socks.port";
		}

		/**
		 * @return "mail.smtp.localaddress"
		 */
		@Override
		public String propertyNameLocalAddress() {
			return "mail.smtp.localaddress";
		}

		/**
		 * @return "mail.smtp.localport"
		 */
		@Override
		public String propertyNameLocalPort() {
			return "mail.smtp.localport";
		}

		/**
		 * @return "mail.smtp.localhost"
		 */
		@Override
		public String propertyNameLocalHost() {
			return "mail.smtp.localhost";
		}

		/**
		 * @return "mail.smtp.connectiontimeout"
		 */
		@Override
		public String propertyNameConnectionTimeout() {
			return "mail.smtp.connectiontimeout";
		}

		/**
		 * @return "mail.smtp.timeout"
		 */
		@Override
		public String propertyNameTimeout() {
			return "mail.smtp.timeout";
		}

		/**
		 * @return "mail.smtp.writetimeout"
		 */
		@Override
		public String propertyNameWriteTimeout() {
			return "mail.smtp.writetimeout";
		}

		/**
		 * @return "mail.smtp.from"
		 */
		@Override
		public String propertyNameEnvelopeFrom() {
			return "mail.smtp.from";
		}

		/**
		 * @return "mail.smtp.ssl.trust"
		 */
		@Override
		public String propertyNameSSLTrust() {
			return "mail.smtp.ssl.trust";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory"
		 */
		@Override
		public String propertyNameSSLSocketFactory() {
			return "mail.smtp.ssl.socketFactory";
		}

		/**
		 * @return "mail.smtp.ssl.socketFactory.class"
		 */
		@Override
		public String propertyNameSSLSocketFactoryClass() {
			return "mail.smtp.ssl.socketFactory.class";
		}

		/**
		 * @return {@value org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_OAUTH_PORT}
		 * @see org.simplejavamail.api.mailer.MailerGenericBuilder#DEFAULT_SMTP_OAUTH_PORT
		 */
		@Override
		public int getDefaultServerPort() {
			return DEFAULT_SMTP_OAUTH_PORT;
		}

		/**
		 * @return "mail.smtp.ssl.checkserveridentity"
		 */
		@Override
		public String propertyNameCheckServerIdentity() {
			return "mail.smtp.ssl.checkserveridentity";
		}
	},

	/**
	 * XOAUTH2 authentication over implicit TLS: the connection is encrypted from its first byte, with port 465 used when
	 * no port is configured. Certificate-chain and server-identity checks follow the same defaults as {@link #SMTPS}.
	 * <p>
	 * Supply a fixed access token as the SMTP password or register an {@link OAuth2AccessTokenProvider}; configuring both
	 * is rejected. Providers are resolved lazily for each physical connection or reconnection, not for every message on
	 * an already-connected pooled transport. The application owns token acquisition, caching and refresh.
	 * <p>
	 * This preset selects the {@code smtps} protocol, its {@code mail.smtps.*} endpoint/TLS properties, and
	 * {@code mail.smtps.auth.mechanisms=XOAUTH2}. It retains SMTPS's {@code quitwait=false} default and does not negotiate
	 * STARTTLS. A contradictory regular-builder protocol override is rejected. Explicit trust or identity exceptions
	 * remain available; caller-owned Sessions and custom transports retain their existing configuration ownership.
	 * Choose {@link #SMTP_OAUTH2} for OAuth2 after mandatory STARTTLS instead.
	 */
	SMTPS_OAUTH2 {
		@Override
		public Properties generateProperties() {
			final Properties properties = SMTPS.generateProperties();
			properties.putAll(super.generateProperties());
			properties.put("mail.smtps.auth.mechanisms", "XOAUTH2");
			return properties;
		}

		// Reuse SMTPS's protocol-specific definitions rather than introducing a second independently maintained set.
		@Override public String propertyNameHost() { return SMTPS.propertyNameHost(); }
		@Override public String propertyNamePort() { return SMTPS.propertyNamePort(); }
		@Override public String propertyNameUsername() { return SMTPS.propertyNameUsername(); }
		@Override public String propertyNameAuthenticate() { return SMTPS.propertyNameAuthenticate(); }
		@Override public String propertyNameSocksHost() { return SMTPS.propertyNameSocksHost(); }
		@Override public String propertyNameSocksPort() { return SMTPS.propertyNameSocksPort(); }
		@Override public String propertyNameLocalAddress() { return SMTPS.propertyNameLocalAddress(); }
		@Override public String propertyNameLocalPort() { return SMTPS.propertyNameLocalPort(); }
		@Override public String propertyNameLocalHost() { return SMTPS.propertyNameLocalHost(); }
		@Override public String propertyNameConnectionTimeout() { return SMTPS.propertyNameConnectionTimeout(); }
		@Override public String propertyNameTimeout() { return SMTPS.propertyNameTimeout(); }
		@Override public String propertyNameWriteTimeout() { return SMTPS.propertyNameWriteTimeout(); }
		@Override public String propertyNameEnvelopeFrom() { return SMTPS.propertyNameEnvelopeFrom(); }
		@Override public String propertyNameSSLTrust() { return SMTPS.propertyNameSSLTrust(); }
		@Override public String propertyNameSSLSocketFactory() { return SMTPS.propertyNameSSLSocketFactory(); }
		@Override public String propertyNameSSLSocketFactoryClass() { return SMTPS.propertyNameSSLSocketFactoryClass(); }
		@Override public String propertyNameCheckServerIdentity() { return SMTPS.propertyNameCheckServerIdentity(); }
		@Override public int getDefaultServerPort() { return SMTPS.getDefaultServerPort(); }
	};
	
	private static final Logger LOGGER = LoggerFactory.getLogger(TransportStrategy.class);
	
	/**
	 * Marker property used to track which {@link TransportStrategy} has been used. This way we can differentiate between preconfigured custom
	 * <code>Session</code> and sessions created by a <code>Mailer</code> instance, without checking each and every property for a specific strategy.
	 * <p>
	 * This is nescesary in case Simple Java Mail was used first to create an independant Session instance which is later used
	 * as a custom session when sending emails.
	 */
	private static final String TRANSPORT_STRATEGY_MARKER = "simplejavamail.transportstrategy";

	/**
	 * This is used internally to keep the OAuth2 token in the Session, rather than passing the token troughout the code explicitly.
	 * <br>
	 * All other properties have a fixed property name in Jakarta Mail, but not for the OAuth2 token (that I'm aware of), so that's why we
	 * manually manage this property.
	 */
	public static final String OAUTH2_TOKEN_PROPERTY = "simplejavamail.oauth2.token";

	/**
	 * Internal Session bridge for a runtime OAuth2 access-token provider. This property contains a {@link java.util.function.Supplier}
	 * object and is intentionally not part of string-based property or CLI configuration.
	 */
	public static final String OAUTH2_TOKEN_PROVIDER_PROPERTY = "simplejavamail.oauth2.token.provider";
	
	/**
	 * For internal use only.
	 */
	public Properties generateProperties() {
		final Properties properties = new Properties();
		properties.put(TRANSPORT_STRATEGY_MARKER, name());
		return properties;
	}

	/**
	 * For internal use only.
	 */
	public abstract String propertyNameHost();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNamePort();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameUsername();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameAuthenticate();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameSocksHost();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameSocksPort();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameLocalAddress();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameLocalPort();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameLocalHost();
	/** @return Provider property for permitting envelope PIPELINING on this transport's protocol. */
	public String propertyNamePipelining() {
		return this == SMTPS || this == SMTPS_OAUTH2 ? "mail.smtps.pipelining" : "mail.smtp.pipelining";
	}
	/**
	 * For internal use only.
	 *
	 * @see "SMTP.propertyNameConnectionTimeout()"
	 * @see "SMTPS.propertyNameConnectionTimeout()"
	 * @see "SMTP_TLS.propertyNameConnectionTimeout()"
	 */
	public abstract String propertyNameConnectionTimeout();
	/**
	 * For internal use only.
	 *
	 * @see "SMTP.propertyNameWriteTimeout()"
	 * @see "SMTPS.propertyNameWriteTimeout()"
	 * @see "SMTP_TLS.propertyNameWriteTimeout()"
	 */
	public abstract String propertyNameWriteTimeout();
	/**
	 * For internal use only.
	 *
	 * @see "SMTP.propertyNameTimeout()"
	 * @see "SMTPS.propertyNameTimeout()"
	 * @see "SMTP_TLS.propertyNameTimeout()"
	 */
	public abstract String propertyNameTimeout();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameEnvelopeFrom();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameSSLTrust();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameSSLSocketFactory();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameSSLSocketFactoryClass();
	/**
	 * For internal use only.
	 */
	public abstract String propertyNameCheckServerIdentity();
	/**
	 * For internal use only.
	 */
	public abstract int getDefaultServerPort();
	
	/**
	 * For internal use only.
	 *
	 * @param session The session to determine the current transport strategy for
	 * @return Which strategy matches the current Session properties.
	 * @see #TRANSPORT_STRATEGY_MARKER
	 * @see #generateProperties()
	 */
	@Nullable
	public static TransportStrategy findStrategyForSession(final Session session) {
		final String transportStrategyMarker = session.getProperty(TRANSPORT_STRATEGY_MARKER);
		if (transportStrategyMarker != null) {
			return TransportStrategy.valueOf(transportStrategyMarker);
		}
		return null;
	}

	public String toString(final Properties properties) {
		return format("session (host: %s, port: %s, username: %s, authenticate: %s, oauth2: %s, transport: %s)",
				diagnosticProperty(properties, propertyNameHost(), null),
				diagnosticProperty(properties, propertyNamePort(), Integer.class),
				diagnosticProperty(properties, propertyNameUsername(), null),
				diagnosticProperty(properties, propertyNameAuthenticate(), Boolean.class),
				properties.containsKey(TransportStrategy.OAUTH2_TOKEN_PROPERTY) || properties.containsKey(TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY),
				this);
	}

	private static String diagnosticProperty(final Properties properties, final String name, @Nullable final Class<?> directType) {
		final Object direct = properties.get(name);
		if (directType != null && directType.isInstance(direct)) {
			return PropertyDiagnosticText.renderValue(direct);
		}
		final String text = properties.getProperty(name);
		return PropertyDiagnosticText.renderValue(text != null ? text : direct);
	}
}
