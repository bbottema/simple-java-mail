package org.simplejavamail.mailer;

import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.ConnectionConflictPolicy;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.SendFailedException;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SessionDebugOutput;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.converter.EmailConverter;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.FinalizedMimeMessage;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.util.TestDataHelper;
import testutil.ConfigLoaderTestHelper;
import testutil.EmailHelper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLSocketFactory;

import static demo.ResourceFolderHelper.determineResourceFolder;
import static jakarta.mail.Message.RecipientType.TO;
import static java.util.Calendar.APRIL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTPS;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.config.ConfigLoader.Property.OPPORTUNISTIC_TLS;

@SuppressWarnings("unused")
public class MailerTest {
	private SimpleJavaMailConfig config;
	private SimpleJavaMail simpleJavaMail;

	private static final String RESOURCES_PKCS = determineResourceFolder("simple-java-mail") + "/test/resources/pkcs12";
	private static final String COUNTING_TRANSPORT_STATE_KEY = MailerTest.class.getName() + ".countingTransportState";

	@BeforeEach
	public void configureMailerDefaults() {
		// This fixture exercises deliberate replacement of a complete imported connection baseline.
		String s = "simplejavamail.javaxmail.debug=true\n"
				+ "simplejavamail.connection.conflictpolicy=ALLOW_EXPLICIT_OVERRIDES\n"
				+ "simplejavamail.transportstrategy=SMTP_TLS\n"
				+ "simplejavamail.smtp.host=smtp.default.com\n"
				+ "simplejavamail.smtp.port=25\n"
				+ "simplejavamail.smtp.username=username smtp\n"
				+ "simplejavamail.smtp.password=password smtp\n"
				+ "simplejavamail.javaxmail.debug.out=STDERR\n"
				+ "simplejavamail.proxy.host=proxy.default.com\n"
				+ "simplejavamail.proxy.port=1080\n"
				+ "simplejavamail.proxy.username=username proxy\n"
				+ "simplejavamail.proxy.password=password proxy\n"
				+ "simplejavamail.defaults.trustedhosts=192.168.1.122;mymailserver.com;ix55432y\n"
				+ "simplejavamail.extraproperties.extra-properties-property1=value1\n"
				+ "simplejavamail.extraproperties.extra-properties-property2=value2";

		config = ConfigLoader.builder()
				.withInputStream(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)))
				.load();
		simpleJavaMail = SimpleJavaMail.withConfig(config);
	}
	
	@Test
	public void createMailSession_MinimalConstructor_WithoutConfig() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final UUID clusterKey = UUID.randomUUID();
		try (Mailer mailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25, null, null).withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(clusterKey).build()).buildMailer();
			 Mailer otherMailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25).withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(clusterKey).build()).buildMailer()) {
			assertThat(mailer.getOperationalConfig().getSslHostsToTrust()).isEmpty();
			final Session session = mailer.getSession();

			assertThat(session.getDebug()).isFalse();
			assertThat(mailer.getOperationalConfig().getDebugConfig().getPrinter()).isNull();
			assertThat(session.getProperty("mail.smtp.host")).isEqualTo("host");
			assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
			assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");

			assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
			assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("false");
			assertThat(session.getProperty("mail.smtp.ssl.trust")).isNull();
			assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");

			assertThat(session.getProperty("mail.smtp.user")).isNull();
			assertThat(session.getProperty("mail.smtp.auth")).isNull();
			assertThat(session.getProperty("mail.smtp.socks.host")).isNull();
			assertThat(session.getProperty("mail.smtp.socks.port")).isNull();
			assertThat(session.getProperty("extra1")).isNull();
			assertThat(session.getProperty("extra2")).isNull();
			assertThat(session.getProperty("extra-properties-property1")).isNull();
			assertThat(session.getProperty("extra-properties-property2")).isNull();
			assertThat(mailer.getOperationalConfig().getClusterKey()).isEqualTo(clusterKey);

			assertThatThrownBy(() -> simpleJavaMail.mailerBuilder(session).withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(clusterKey).build()).buildMailer())
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs to another Mailer");
			assertThat(session.getProperties()).isNotEqualTo(otherMailer.getSession().getProperties());

			// Compare supplied settings without removing runtime ownership from either live Session.
			final Properties firstSettings = new Properties();
			firstSettings.putAll(session.getProperties());
			final Properties secondSettings = new Properties();
			secondSettings.putAll(otherMailer.getSession().getProperties());
			assertThat(firstSettings.remove("SESSION_BASED_EMAIL_TO_MIME_MESSAGE_CONVERTER_KEY"))
					.isNotSameAs(secondSettings.remove("SESSION_BASED_EMAIL_TO_MIME_MESSAGE_CONVERTER_KEY"));
			assertThat(firstSettings.remove("mail.smtp.socketFactory")).isNotSameAs(secondSettings.remove("mail.smtp.socketFactory"));
			assertThat(firstSettings.remove("mail.smtp.executor.writetimeout"))
					.isNotSameAs(secondSettings.remove("mail.smtp.executor.writetimeout"));
			assertThat(firstSettings.remove("org.simplejavamail.internal.mailerOwner"))
					.isNotSameAs(secondSettings.remove("org.simplejavamail.internal.mailerOwner"));
			assertThat(firstSettings).isEqualTo(secondSettings);
		}
	}

	@Test
	public void createMailSession_SecureTLSDefaults_AllTransportStrategies() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		assertSecureTLSDefaults(TransportStrategy.SMTP, "mail.smtp");
		assertSecureTLSDefaults(SMTP_TLS, "mail.smtp");
		assertSecureTLSDefaults(SMTPS, "mail.smtps");
	}

	@Test
	public void createMailSession_ExplicitTLSCertificateTrustOverrides() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		Mailer trustAllMailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25)
				.withTransportStrategy(SMTP_TLS)
				.withTlsConfig(TlsConfig.builder().trustingAllHosts(true).build())
				.buildMailer();
		assertThat(trustAllMailer.getOperationalConfig().isTrustAllSSLHost()).isTrue();
		assertThat(trustAllMailer.getSession().getProperty("mail.smtp.ssl.trust")).isEqualTo("*");
		assertThat(trustAllMailer.getSession().getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");

		Mailer trustedHostMailer = simpleJavaMail.mailerBuilder().withSMTPServer("smtp.internal.example", 465)
				.withTransportStrategy(SMTPS)
				.withTlsConfig(TlsConfig.builder().trustingSSLHosts("smtp.internal.example").build())
				.buildMailer();
		assertThat(trustedHostMailer.getOperationalConfig().isTrustAllSSLHost()).isFalse();
		assertThat(trustedHostMailer.getSession().getProperty("mail.smtps.ssl.trust")).isEqualTo("smtp.internal.example");
		assertThat(trustedHostMailer.getSession().getProperty("mail.smtps.ssl.checkserveridentity")).isEqualTo("true");
	}
	
	@Test
	public void createMailSession_AnonymousProxyConstructor_WithoutConfig() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		Mailer mailer = createConfiguredMailerBuilder(false, "", SMTP_TLS).buildMailer();
		
		Session session = mailer.getSession();
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("smtp host");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");
		
		assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
		
		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.socks.host")).isEqualTo("proxy host");
		assertThat(session.getProperty("mail.smtp.socks.port")).isEqualTo("1080");
		assertThat(session.getProperty("extra1")).isEqualTo("value1");
		assertThat(session.getProperty("extra2")).isEqualTo("value2");
		assertThat(session.getProperty("extra-properties-property1")).isNull();
		assertThat(session.getProperty("extra-properties-property2")).isNull();
	}

	@Test
	public void usingSession_AnonymousProxy_OverridesOnlySocksRoute() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "caller-smtp.example.com");
		properties.setProperty("mail.smtp.port", "2525");
		properties.setProperty("mail.smtp.starttls.required", "true");
		properties.setProperty("mail.smtp.socks.host", "old-proxy.example.com");
		properties.setProperty("mail.smtp.socks.port", "9999");
		properties.setProperty("caller.property", "unchanged");
		final Session session = Session.getInstance(properties);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES)
				.withProxyConfig(SocksProxyConfig.builder().withHost("proxy.example.com").withPort(1080).build())
				.buildMailer()) {
			assertThat(mailer.getSession()).isSameAs(session);
			assertThat(session.getProperty("mail.smtp.host")).isEqualTo("caller-smtp.example.com");
			assertThat(session.getProperty("mail.smtp.port")).isEqualTo("2525");
			assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
			assertThat(session.getProperty("mail.smtp.socks.host")).isEqualTo("proxy.example.com");
			assertThat(session.getProperty("mail.smtp.socks.port")).isEqualTo("1080");
			assertThat(session.getProperty("mail.smtps.socks.host")).isNull();
			assertThat(session.getProperty("caller.property")).isEqualTo("unchanged");
		}
	}

	@Test
	public void usingSession_AuthenticatedProxy_UsesTheDirectRemoteRoute() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "caller-smtp.example.com");
		properties.setProperty("mail.smtp.socks.host", "old-proxy.example.com");
		properties.setProperty("mail.smtp.socks.port", "9999");
		properties.setProperty("caller.property", "unchanged");
		final Session session = Session.getInstance(properties);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES)
				.withProxyConfig(SocksProxyConfig.builder().withHost("proxy.example.com").withPort(1080).withUsername("proxy-user").withPassword("proxy-password").build())
				.buildMailer()) {
			assertThat(mailer.getSession()).isSameAs(session);
			assertThat(session.getProperty("mail.smtp.host")).isEqualTo("caller-smtp.example.com");
			assertAuthenticatedProxyRoute(mailer, "proxy.example.com", 1080);
			assertThat(session.getProperty("mail.smtps.socks.host")).isNull();
			assertThat(session.getProperty("caller.property")).isEqualTo("unchanged");
			assertThat(mailer.getProxyConfig().getRemoteProxyHost()).isEqualTo("proxy.example.com");
			assertThat(mailer.getProxyConfig().getRemoteProxyPort()).isEqualTo(1080);
			assertThat(mailer.getProxyConfig().getUsername()).isEqualTo("proxy-user");
			assertThat(mailer.getProxyConfig().getPassword()).isEqualTo("proxy-password");
		}
	}
	
	@Test
	public void createMailSession_MaximumConstructor_WithoutConfig() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		Mailer mailer = createConfiguredMailerBuilder(true, "", SMTP_TLS).buildMailer();
		
		Session session = mailer.getSession();
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("smtp host");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");
		assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertAuthenticatedProxyRoute(mailer, "proxy host", 1080);
		assertThat(session.getProperty("extra1")).isEqualTo("value1");
		assertThat(session.getProperty("extra2")).isEqualTo("value2");
		assertThat(session.getProperty("extra-properties-property1")).isNull();
		assertThat(session.getProperty("extra-properties-property2")).isNull();
	}
	
	@Test
	public void createMailSession_MinimalConstructor_WithConfig() {
		Mailer mailer = simpleJavaMail.mailerBuilder().buildMailer();
		Session session = mailer.getSession();

		assertThat(mailer.getOperationalConfig().getSslHostsToTrust()).containsExactlyInAnyOrder(
				"192.168.1.122", "mymailserver.com", "ix55432y");
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getDebugOut()).isSameAs(System.err);
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("smtp.default.com");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");
		assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertAuthenticatedProxyRoute(mailer, "proxy.default.com", 1080);
		assertThat(session.getProperty("extra1")).isNull();
		assertThat(session.getProperty("extra2")).isNull();
		assertThat(session.getProperty("extra-properties-property1")).isEqualTo("value1");
		assertThat(session.getProperty("extra-properties-property2")).isEqualTo("value2");
	}

	@Test
	public void createMailSession_WithJavaDebugPrinter() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		PrintStream debugPrinter = new PrintStream(new ByteArrayOutputStream());

		Mailer mailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25, null, null)
				.withDebugConfig(SessionDebugConfig.builder().withEnabled(true).withPrinter(debugPrinter).build())
				.buildMailer();

		assertThat(mailer.getSession().getDebug()).isTrue();
		assertThat(mailer.getSession().getDebugOut()).isSameAs(debugPrinter);
		assertThat(mailer.getOperationalConfig().getDebugConfig().getPrinter()).isSameAs(debugPrinter);
	}

	@Test
	public void createMailSession_WithBuiltInDebugOutput() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		Mailer mailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25, null, null)
				.withDebugConfig(SessionDebugConfig.builder().withEnabled(true).withOutput(SessionDebugOutput.STDERR).build())
				.buildMailer();

		assertThat(mailer.getSession().getDebug()).isTrue();
		assertThat(mailer.getSession().getDebugOut()).isSameAs(System.err);
		assertThat(mailer.getOperationalConfig().getDebugConfig().getOutput()).isEqualTo(SessionDebugOutput.STDERR);
		assertThat(mailer.getOperationalConfig().getDebugConfig().getPrinter()).isNull();
	}

	@Test
	public void createMailSession_WithBuiltInSlf4jDebugOutput() {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		Mailer mailer = simpleJavaMail.mailerBuilder().withSMTPServer("host", 25, null, null)
				.withDebugConfig(SessionDebugConfig.builder().withEnabled(true).withOutput(SessionDebugOutput.SLF4J).build())
				.buildMailer();

		assertThat(mailer.getSession().getDebug()).isTrue();
		assertThat(mailer.getOperationalConfig().getDebugConfig().getOutput()).isEqualTo(SessionDebugOutput.SLF4J);
		assertThat(mailer.getOperationalConfig().getDebugConfig().getPrinter()).isNull();
		assertThat(mailer.getSession().getDebugOut()).isNotNull();
		assertThat(mailer.getSession().getDebugOut()).isNotSameAs(System.out);
		assertThat(mailer.getSession().getDebugOut()).isNotSameAs(System.err);
		final Logger logger = (Logger) LogManager.getLogger("org.simplejavamail.javamail.debug");
		final Level previousLevel = logger.getLevel();
		final List<String> messages = new ArrayList<>();
		final AbstractAppender capture = new AbstractAppender("mailer-debug-test", null, null, true, Property.EMPTY_ARRAY) {
			@Override public void append(final LogEvent event) {
				messages.add(event.getMessage().getFormattedMessage());
			}
		};
		capture.start();
		logger.addAppender(capture);
		logger.setLevel(Level.DEBUG);
		try {
			mailer.getSession().getDebugOut().print("first\r\nsecond\n");
			assertThat(messages).containsExactly("first", "second");
		} finally {
			logger.setLevel(previousLevel);
			logger.removeAppender(capture);
			capture.stop();
		}
	}

	@Test
	public void createMailSession_MinimalConstructor_WithConfig_OPPORTUNISTIC_TLS() {
		Properties properties = new Properties();
		properties.setProperty(OPPORTUNISTIC_TLS.key(), "false");
		properties.setProperty("simplejavamail.extraproperties.extra-properties-property2", "override");
		final SimpleJavaMail configuredMail = SimpleJavaMail.withConfig(ConfigLoader.builder()
				.withConfig(config)
				.withProperties("test overrides", properties)
				.load());

		Mailer mailer = configuredMail.mailerBuilder().withTransportStrategy(TransportStrategy.SMTP).buildMailer();
		Session session = mailer.getSession();

		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("smtp.default.com");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");

		assertThat(session.getProperty("mail.smtp.starttls.enable")).isNull();
		assertThat(session.getProperty("mail.smtp.starttls.required")).isNull();
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");

		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertAuthenticatedProxyRoute(mailer, "proxy.default.com", 1080);
		assertThat(session.getProperty("extra-properties-property1")).isEqualTo("value1");
		assertThat(session.getProperty("extra-properties-property2")).isEqualTo("override");
	}

	@Test
	public void createMailSession_MinimalConstructor_WithConfig_OPPORTUNISTIC_TLS_BuilderOverride() {
		Properties properties = new Properties();
		properties.setProperty(OPPORTUNISTIC_TLS.key(), "false");
		final SimpleJavaMail configuredMail = SimpleJavaMail.withConfig(ConfigLoader.builder()
				.withConfig(config)
				.withProperties("test overrides", properties)
				.load());

		Mailer mailer = configuredMail.mailerBuilder()
				.withTransportStrategy(TransportStrategy.SMTP)
				.withTlsConfig(TlsConfig.builder().withOpportunisticTLS(true).build())
				.buildMailer();
		Session session = mailer.getSession();
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("smtp.default.com");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");
		
		assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("false");
		assertThat(session.getProperty("mail.smtp.ssl.trust")).isEqualTo("192.168.1.122 mymailserver.com ix55432y");
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
		
		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertAuthenticatedProxyRoute(mailer, "proxy.default.com", 1080);
	}
	
	@Test
	public void createMailSession_MaximumConstructor_WithConfig() {
		Mailer mailer = createConfiguredMailerBuilder(false, "overridden ", SMTP_TLS).buildMailer();
		
		Session session = mailer.getSession();
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtp.host")).isEqualTo("overridden smtp host");
		assertThat(session.getProperty("mail.smtp.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtp");
		assertThat(session.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
		assertThat(session.getProperty("mail.smtp.user")).isEqualTo("overridden username smtp");
		assertThat(session.getProperty("mail.smtp.auth")).isEqualTo("true");
		assertAuthenticatedProxyRoute(mailer, "overridden proxy host", 1080);
		assertThat(session.getProperty("extra1")).isEqualTo("overridden value1");
		assertThat(session.getProperty("extra2")).isEqualTo("overridden value2");
	}
	
	@Test
	public void createMailSession_MaximumConstructor_WithConfig_TLS() {
		Mailer mailer = createConfiguredMailerBuilder(false, "overridden ", SMTPS).buildMailer();
		
		Session session = mailer.getSession();
		
		assertThat(session.getDebug()).isTrue();
		assertThat(session.getProperty("mail.smtps.host")).isEqualTo("overridden smtp host");
		assertThat(session.getProperty("mail.smtps.port")).isEqualTo("25");
		assertThat(session.getProperty("mail.transport.protocol")).isEqualTo("smtps");
		assertThat(session.getProperty("mail.smtps.quitwait")).isEqualTo("false");
		assertThat(session.getProperty("mail.smtps.user")).isEqualTo("overridden username smtp");
		assertThat(session.getProperty("mail.smtps.auth")).isEqualTo("true");
		assertThat(session.getProperty("extra1")).isEqualTo("overridden value1");
		assertThat(session.getProperty("extra2")).isEqualTo("overridden value2");
	}

	@Test
	public void testDKIMPriming()
			throws IOException {
		final EmailPopulatingBuilder emailPopulatingBuilder = EmailHelper
				.createDummyEmailBuilder(true, false, false, true, false, false)
				.from("Mr Sender", "mr.sender@supersecret-testing-domain.com");

		// System.out.println(printBase64Binary(Files.readAllBytes(Paths.get("D:\\keys\\dkim.der")))); // needs jdk 1.7
		String privateDERkeyBase64 =
				"MIICdgIBADANBgkqhkiG9w0BAQEFAASCAmAwggJcAgEAAoGBAMYuC7ZjFBSWJtP6JH8w1deJE+5sLwkUacZcW4MTVQXTM33BzN8Ec64KO1Hk2B9oxkpdunKt"
						+ "BggwbWMlGU5gGu4PpQ20cdPcfBIkUMlQKaakHPPGNYaF9dQaZIRy8XON6g1sOJGALXtUYX1r5hdDH13kC/YBw9f1Dsi2smrB0qabAgMBAAECgYAdWbBuYJoWum4hssg49hiVhT2ob+k"
						+ "/ZQCNWhxLe096P18+3rbiyJwBSI6kgEnpzPChDuSQG0PrbpCkwFfRHbafDIPiMi5b6YZkJoFmmOmBHsewS1VdR/phk+aPQV2SoJ0S0FAGZkOnOkagHfmEMSgjZzTpJouu5NU8mwqz8z"
						+ "/s0QJBAOUnELTMG/Se3Pw4FQ49K49lA81QaMoL63lYIEvc6uSVoJSEcrBFxv5sfJW2LFWs8VIDyTvYzsCjLwZj6nwA3k0CQQDdZgVHX7crlpUxO/cjKtTa/Nq9S6XLv3S6XX3YJJ9/Z"
						+ "pYpqAWJbbR+8scBgVxS+9NLLeHhlx/EvkaZRdLhwRyHAkEAtr1ThkqrFIXHxt9Wczd20HCG+qlgF5gv3WHYx4bSTx2/pBCHgWjzyxtqst1HN7+l5nicdrxsDJVVv+vYJ7FtlQJAWPgG"
						+ "Zwgvs3Rvv7k5NwifQOEbhbZAigAGCF5Jk/Ijpi6zaUn7754GSn2FOzWgxDguUKe/fcgdHBLai/1jIRVZQQJAXF2xzWMwP+TmX44QxK52QHVI8mhNzcnH7A311gWns6AbLcuLA9quwjU"
						+ "YJMRlfXk67lJXCleZL15EpVPrQ34KlA==";

		emailPopulatingBuilder.signWithDomainKey(DkimConfig.builder()
						.dkimPrivateKeyData(new ByteArrayInputStream(Base64.getDecoder().decode(privateDERkeyBase64)))
						.dkimSigningDomain("supersecret-testing-domain.com")
						.dkimSelector("dkim1")
						.excludedHeadersFromDkimDefaultSigningList("Reply-To")
				.build());
		MimeMessage dkimSignedMessage = EmailConverter.emailToMimeMessage(emailPopulatingBuilder.buildEmail());
		// success, hooking into the DKIM library did not produce an error
		assertThat(dkimSignedMessage).isInstanceOf(FinalizedMimeMessage.class);
		assertThat(((FinalizedMimeMessage) dkimSignedMessage).getProtectionState())
				.isEqualTo(FinalizedMimeMessage.ProtectionState.FINAL_WIRE_SIGNED);
		assertThat(EmailConverter.mimeMessageToEmail(dkimSignedMessage).getHeaders()).containsKey("DKIM-Signature");

		// now trigger the actual signing:
		String eml = EmailConverter.mimeMessageToEML(dkimSignedMessage);
		Email dkimSignedEmail = EmailConverter.emlToEmail(eml);
		// success, signing itself did not produce an error either
		assertThat(dkimSignedEmail.getHeaders()).containsKey("DKIM-Signature");
		assertThat(dkimSignedEmail.getHeaders().get("DKIM-Signature"))
				.isInstanceOf(List.class)
				.hasSize(1)
				.first()
				.isInstanceOf(String.class)
				.asString()
				.satisfies(signature -> assertThat(signature.replaceAll("\\s+", ""))
				.contains(
						"v=1;",
						"a=rsa-sha256;",
						"q=dns/txt;",
						"c=relaxed/relaxed;",
						"s=dkim1;",
						"d=supersecret-testing-domain.com;",
						"i=mr.sender@supersecret-testing-domain.com;",
						"h=Content-Type:MIME-Version:Subject:Message-ID:To:"+/*Reply-To:*/"From:Date;"));
	}

	@Test
	public void testSSLSocketFactoryClassConfig() {
		final Mailer mailer = simpleJavaMail.mailerBuilder()
				.withSMTPServer("host", 25, null, null)
				.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryClass("teh_class").build())
				.buildMailer();

		final Session session = mailer.getSession();

		assertThat(session.getProperties()).contains(new SimpleEntry<String, Object>("mail.smtp.ssl.socketFactory.class", "teh_class"));
		assertThat(session.getProperties()).doesNotContainKey("mail.smtp.ssl.socketFactory");
	}

	@Test
	public void testSSLSocketFactoryClassConfig_SMTPS() {
		final Mailer mailer = simpleJavaMail.mailerBuilder()
				.withSMTPServer("host", 25, null, null)
				.withTransportStrategy(SMTPS)
				.withProxyConfig(SocksProxyConfig.builder().clearProxy().build())
				.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryClass("teh_class").build())
				.buildMailer();

		final Session session = mailer.getSession();

		assertThat(session.getProperties()).contains(new SimpleEntry<String, Object>("mail.smtps.ssl.socketFactory.class", "teh_class"));
		assertThat(session.getProperties()).doesNotContainKey("mail.smtps.ssl.socketFactory");
		assertThat(session.getProperties()).doesNotContainKey("mail.smtp.ssl.socketFactory.class");
	}

	@Test
	public void testSSLSocketFactoryInstanceConfig() {
		final SSLSocketFactory mockFactory = mock(SSLSocketFactory.class);

		final Mailer mailer = simpleJavaMail.mailerBuilder()
				.withSMTPServer("host", 25, null, null)
				.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(mockFactory).build())
				.buildMailer();

		final Session session = mailer.getSession();

		assertConfiguredTlsFactoryDelegatesTo(mailer, "mail.smtp.ssl.socketFactory", mockFactory);
		assertThat(session.getProperties()).doesNotContainKey("mail.smtp.ssl.socketFactory.class");
	}

	@Test
	public void testSSLSocketFactoryInstanceConfig_SMTPS() {
		final SSLSocketFactory mockFactory = mock(SSLSocketFactory.class);

		final Mailer mailer = simpleJavaMail.mailerBuilder()
				.withSMTPServer("host", 25, null, null)
				.withTransportStrategy(SMTPS)
				.withProxyConfig(SocksProxyConfig.builder().clearProxy().build())
				.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(mockFactory).build())
				.buildMailer();

		final Session session = mailer.getSession();

		assertConfiguredTlsFactoryDelegatesTo(mailer, "mail.smtps.ssl.socketFactory", mockFactory);
		assertThat(session.getProperties()).doesNotContainKey("mail.smtps.ssl.socketFactory.class");
		assertThat(session.getProperties()).doesNotContainKey("mail.smtp.ssl.socketFactory");
	}

	@Test
	public void testSSLSocketFactoryCombinedConfig() {
		final SSLSocketFactory mockFactory = mock(SSLSocketFactory.class);

		final Mailer mailer = simpleJavaMail.mailerBuilder()
				.withSMTPServer("host", 25, null, null)
				.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(mockFactory).withCustomSSLFactoryClass("teh_class").build())
				.buildMailer();

		final Session session = mailer.getSession();

		assertConfiguredTlsFactoryDelegatesTo(mailer, "mail.smtp.ssl.socketFactory", mockFactory);
		assertThat(session.getProperties()).doesNotContainKey("mail.smtp.ssl.socketFactory.class");
	}

	private static void assertAuthenticatedProxyRoute(final Mailer mailer, final String remoteHost, final int remotePort) {
		final Session session = mailer.getSession();
		assertThat(MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(session)).isTrue();
		assertThat(mailer.getProxyConfig().getRemoteProxyHost()).isEqualTo(remoteHost);
		assertThat(mailer.getProxyConfig().getRemoteProxyPort()).isEqualTo(remotePort);
		assertThat(session.getProperty("mail.smtp.socks.host")).isEqualTo(remoteHost);
		assertThat(session.getProperty("mail.smtp.socks.port")).isEqualTo(Integer.toString(remotePort));
		assertThat(session.getProperties().get("mail.smtp.socketFactory.transport") != null).isTrue();
	}

	private static void assertConfiguredTlsFactoryDelegatesTo(final Mailer mailer, final String key, final SSLSocketFactory applicationFactory) {
		final Session session = mailer.getSession();
		final Object configured = session.getProperties().get(key);
		final boolean direct = mailer.getProxyConfig().requiresProxy() && mailer.getProxyConfig().requiresAuthentication();
		assertThat(session.getProperties().get(key.replace(".ssl.socketFactory", ".socketFactory.transport")) != null).isEqualTo(direct);
		assertThat(configured).isInstanceOf(SSLSocketFactory.class);
		if (direct) {
			assertThat(MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(session)).isTrue();
			assertThat(configured).as("the native direct hook keeps the application's original TLS factory identity").isSameAs(applicationFactory);
		} else {
			assertThat(configured).isNotSameAs(applicationFactory);
		}
		final String[] ciphers = {"synthetic cipher selection"};
		when(applicationFactory.getDefaultCipherSuites()).thenReturn(ciphers);
		assertThat(((SSLSocketFactory) configured).getDefaultCipherSuites()).isSameAs(ciphers);
		verify(applicationFactory).getDefaultCipherSuites();
	}

	@Test
	public void testDKIMPrimingAndSmimeCombo()
			throws IOException {
		final EmailPopulatingBuilder emailPopulatingBuilder = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false)
				.from("sender@supersecret-testing-domain.com");

		// System.out.println(printBase64Binary(Files.readAllBytes(Paths.get("D:\\keys\\dkim.der")))); // needs jdk 1.7
		String privateDERkeyBase64 =
				"MIICdgIBADANBgkqhkiG9w0BAQEFAASCAmAwggJcAgEAAoGBAMYuC7ZjFBSWJtP6JH8w1deJE+5sLwkUacZcW4MTVQXTM33BzN8Ec64KO1Hk2B9oxkpdunKt"
						+ "BggwbWMlGU5gGu4PpQ20cdPcfBIkUMlQKaakHPPGNYaF9dQaZIRy8XON6g1sOJGALXtUYX1r5hdDH13kC/YBw9f1Dsi2smrB0qabAgMBAAECgYAdWbBuYJoWum4hssg49hiVhT2ob+k"
						+ "/ZQCNWhxLe096P18+3rbiyJwBSI6kgEnpzPChDuSQG0PrbpCkwFfRHbafDIPiMi5b6YZkJoFmmOmBHsewS1VdR/phk+aPQV2SoJ0S0FAGZkOnOkagHfmEMSgjZzTpJouu5NU8mwqz8z"
						+ "/s0QJBAOUnELTMG/Se3Pw4FQ49K49lA81QaMoL63lYIEvc6uSVoJSEcrBFxv5sfJW2LFWs8VIDyTvYzsCjLwZj6nwA3k0CQQDdZgVHX7crlpUxO/cjKtTa/Nq9S6XLv3S6XX3YJJ9/Z"
						+ "pYpqAWJbbR+8scBgVxS+9NLLeHhlx/EvkaZRdLhwRyHAkEAtr1ThkqrFIXHxt9Wczd20HCG+qlgF5gv3WHYx4bSTx2/pBCHgWjzyxtqst1HN7+l5nicdrxsDJVVv+vYJ7FtlQJAWPgG"
						+ "Zwgvs3Rvv7k5NwifQOEbhbZAigAGCF5Jk/Ijpi6zaUn7754GSn2FOzWgxDguUKe/fcgdHBLai/1jIRVZQQJAXF2xzWMwP+TmX44QxK52QHVI8mhNzcnH7A311gWns6AbLcuLA9quwjU"
						+ "YJMRlfXk67lJXCleZL15EpVPrQ34KlA==";

		emailPopulatingBuilder.signWithDomainKey(DkimConfig.builder()
				.dkimPrivateKeyData(new ByteArrayInputStream(Base64.getDecoder().decode(privateDERkeyBase64)))
				.dkimSigningDomain("supersecret-testing-domain.com")
				.dkimSelector("select")
				.build());
		emailPopulatingBuilder.signWithSmime(SmimeSigningConfig.builder().pkcs12Config(new File(RESOURCES_PKCS + "/smime_keystore.pkcs12"), "letmein", "smime_test_user_alias_rsa", "letmein").signatureAlgorithm(null).build());
		emailPopulatingBuilder.encryptWithSmime(SmimeEncryptionConfig.builder().x509Certificate(new File(RESOURCES_PKCS + "/smime_test_user.pem.standard.crt")).keyEncapsulationAlgorithm(null).cipherAlgorithm(null).build());

		MimeMessage mimeMessage = EmailConverter.emailToMimeMessage(emailPopulatingBuilder.buildEmail());
		// success, signing did not produce an error
		assertThat(mimeMessage).isInstanceOf(FinalizedMimeMessage.class);
		assertThat(((FinalizedMimeMessage) mimeMessage).getProtectionState())
				.isEqualTo(FinalizedMimeMessage.ProtectionState.FINAL_WIRE_SIGNED);
	}
	
	@Test
	public void testParser()
			throws Exception {
		final EmailPopulatingBuilder emailPopulatingBuilderNormal = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false);
		
		// let's try producing and then consuming a MimeMessage ->
		// (bounce recipient is not part of the Mimemessage but the Envelope and is not received back on the MimeMessage
		emailPopulatingBuilderNormal.clearBounceTo();
		emailPopulatingBuilderNormal.fixingSentDate(new GregorianCalendar(2011, APRIL, 1, 3, 51).getTime()); // always generated when producing mime message
		final Email emailNormal = emailPopulatingBuilderNormal.buildEmail();
		final MimeMessage mimeMessage = EmailConverter.emailToMimeMessage(emailNormal);
		final Email emailFromMimeMessage = EmailConverter.mimeMessageToEmail(mimeMessage);
		
		TestDataHelper.retrofitLostOriginalAttachmentNames(emailFromMimeMessage);

		assertThat(emailFromMimeMessage.getId()).isEqualTo(mimeMessage.getMessageID());
		assertThat(emailFromMimeMessage.getSubject()).isEqualTo(emailNormal.getSubject());
		assertThat(emailFromMimeMessage.getPlainText()).isEqualTo(emailNormal.getPlainText());
		assertThat(emailFromMimeMessage.getHTMLText()).isEqualTo(emailNormal.getHTMLText());
		assertThat(emailFromMimeMessage.getRecipients()).isEqualTo(emailNormal.getRecipients());
		assertThat(emailFromMimeMessage.getAttachments()).hasSameSizeAs(emailNormal.getAttachments());
		assertThat(emailFromMimeMessage.getEmbeddedImages()).hasSameSizeAs(emailNormal.getEmbeddedImages());
	}

	@Test
	public void testCustomMailer_sendEmail() throws IOException {
		final Email email = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false).buildEmail();
		final CustomMailer customMailerMock = mock(CustomMailer.class);

		getMailerWithCustomMailer(customMailerMock).sync().sendMail(email);

		verify(customMailerMock).sendMessage(any(OperationalConfig.class), any(Session.class), any(Email.class), any(MimeMessage.class));
		verifyNoMoreInteractions(customMailerMock);
	}

	@Test
	public void testSendMailAndGetReceipt_returnsSmtpServerResponse() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		MailSubmissionReceipt receipt;
		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			receipt = mailer.sync().sendMail(createBatchEmail("Receipt email", "receipt@example.com"));
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(1);
		assertThat(receipt.getEmailId()).isEqualTo(transportState.sentMessages.get(0).getMessageID());
		assertThat(receipt.getSubmittedAt()).isNotNull();
		assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
		assertThat(receipt.hasServerAcceptanceInformation()).isTrue();
		assertThat(receipt.isAcceptedForAtLeastOneRecipient()).isTrue();
		assertThat(receipt.getAcceptedRecipients()).containsExactly("receipt@example.com");
		assertThat(receipt.getValidUnsentRecipients()).isEmpty();
		assertThat(receipt.getInvalidRecipients()).isEmpty();
		assertThat(receipt.getSmtpResponse()).isPresent();
		SmtpServerResponse smtpResponse = receipt.getSmtpResponse().get();
		assertThat(smtpResponse.getReturnCode()).isEqualTo(250);
		assertThat(smtpResponse.getResponse()).isEqualTo("250 queued as simple-java-mail-test-1");
		assertThat(smtpResponse.isPositiveCompletionReply()).isTrue();
	}

	@Test
	public void testSendMailAndGetReceipt_asyncCompletesWithReceipt() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		MailSubmissionReceipt receipt;
		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			receipt = mailer.async().sendMail(createBatchEmail("Async receipt email", "receipt@example.com")).getCompletion().get();
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(receipt.isAcceptedForAtLeastOneRecipient()).isTrue();
		assertThat(receipt.getSmtpResponse()).isPresent();
		assertThat(receipt.getSmtpResponse().get().getResponse()).isEqualTo("250 queued as simple-java-mail-test-1");
	}

	@Test
	public void testSendMailAndGetReceipt_customMailerHasNoSmtpResponse() throws Exception {
		final Email email = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false).buildEmail();
		final CustomMailer customMailerMock = mock(CustomMailer.class);

		MailSubmissionReceipt receipt;
		try (Mailer mailer = getMailerWithCustomMailer(customMailerMock)) {
			receipt = mailer.sync().sendMail(email);
		}

		assertThat(receipt.getEmailId()).isEqualTo(email.getId());
		assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
		assertThat(receipt.hasServerAcceptanceInformation()).isFalse();
		assertThat(receipt.isAcceptedForAtLeastOneRecipient()).isFalse();
		assertThat(receipt.getAcceptedRecipients()).isEmpty();
		assertThat(receipt.getSmtpResponse()).isNotPresent();
		verify(customMailerMock).sendMessage(any(OperationalConfig.class), any(Session.class), any(Email.class), any(MimeMessage.class));
		verifyNoMoreInteractions(customMailerMock);
	}

	@Test
	public void testSendMailAndGetReceipt_loggingOnlyHasExplicitlyUnknownAcceptance() throws Exception {
		final Email email = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false).buildEmail();

		final MailSubmissionReceipt receipt;
		try (Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withTransportModeLoggingOnly(true)
				.buildMailer()) {
			receipt = mailer.sync().sendMail(email);
		}

		assertThat(receipt.getEmailId()).isEqualTo(email.getId());
		assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
		assertThat(receipt.hasServerAcceptanceInformation()).isFalse();
		assertThat(receipt.getAcceptedRecipients()).isEmpty();
		assertThat(receipt.getValidUnsentRecipients()).isEmpty();
		assertThat(receipt.getInvalidRecipients()).isEmpty();
		assertThat(receipt.getSmtpResponse()).isEmpty();
	}

	@Test
	public void testSendMailAndGetReceipt_partialFailureExposesTransportNeutralRecipientOutcome() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);
		final Address accepted = new jakarta.mail.internet.InternetAddress("accepted@example.com");
		final Address unsent = new jakarta.mail.internet.InternetAddress("unsent@example.com");
		final Address invalid = new jakarta.mail.internet.InternetAddress("invalid@example.com");
		final SendFailedException providerFailure = new SendFailedException("partial failure", null,
				new Address[]{accepted}, new Address[]{unsent}, new Address[]{invalid});
		transportState.failNextSend(providerFailure, 550, "550 one or more recipients rejected");

		final MailSubmissionException failure;
		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			try {
				mailer.sync().sendMail(createBatchEmail("Partial receipt email",
						"accepted@example.com", "unsent@example.com", "invalid@example.com"));
				throw new AssertionError("Expected partial submission to fail");
			} catch (final MailSubmissionException expected) {
				failure = expected;
			}
		}

		assertThat(failure.getCause()).isSameAs(providerFailure);
		assertThat(failure.getStatus()).isEqualTo(MailSubmissionStatus.PARTIALLY_ACCEPTED);
		final MailSubmissionReceipt receipt = failure.getSubmissionReceipt().orElseThrow();
		assertThat(receipt.getEmailId()).isNotNull();
		assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.PARTIALLY_ACCEPTED);
		assertThat(receipt.hasServerAcceptanceInformation()).isTrue();
		assertThat(receipt.isAcceptedForAtLeastOneRecipient()).isTrue();
		assertThat(receipt.getAcceptedRecipients()).containsExactly("accepted@example.com");
		assertThat(receipt.getValidUnsentRecipients()).containsExactly("unsent@example.com");
		assertThat(receipt.getInvalidRecipients()).containsExactly("invalid@example.com");
		assertThat(receipt.getSmtpResponse()).isPresent();
		assertThat(receipt.getSmtpResponse().get().getReturnCode()).isEqualTo(550);
		assertThatThrownBy(() -> receipt.getAcceptedRecipients().add("other@example.com"))
				.isInstanceOf(UnsupportedOperationException.class);
	}

	@Test
	public void testSendMailAndGetReceipt_nonPooledFailureUsesTheSameTransportNeutralOutcome() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);
		final MessagingException providerFailure = new MessagingException("connection dropped after DATA");
		transportState.failNextSend(providerFailure, -1, null);

		try (MockedStatic<ModuleLoader> moduleLoader = Mockito.mockStatic(ModuleLoader.class, Mockito.CALLS_REAL_METHODS)) {
			moduleLoader.when(ModuleLoader::batchModuleAvailable).thenReturn(false);

			try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
				assertThatThrownBy(() -> mailer.sync().sendMail(
						createBatchEmail("Direct unknown receipt email", "unknown@example.com")))
						.isInstanceOfSatisfying(MailSubmissionException.class, failure -> {
							assertThat(failure.getCause()).isSameAs(providerFailure);
							assertThat(failure.getStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
							assertThat(failure.getSubmissionReceipt().orElseThrow().hasServerAcceptanceInformation()).isFalse();
						});
			}
		}

		assertThat(transportState.connectCount).hasValue(1);
		assertThat(transportState.closeCount).hasValue(1);
	}

	@Test
	public void testSendMailAndGetReceipt_asyncUnclassifiedFailureIsExplicitlyUnknown() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);
		final MessagingException providerFailure = new MessagingException("connection dropped after DATA");
		transportState.failNextSend(providerFailure, -1, null);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			try {
				mailer.async().sendMail(createBatchEmail("Unknown receipt email", "unknown@example.com")).getCompletion().get();
				throw new AssertionError("Expected asynchronous submission to fail");
			} catch (final ExecutionException expected) {
				assertThat(expected.getCause()).isInstanceOf(MailSubmissionException.class);
				final MailSubmissionException failure = (MailSubmissionException) expected.getCause();
				assertThat(failure.getCause()).isSameAs(providerFailure);
				assertThat(failure.getStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
				assertThat(failure.getSubmissionReceipt().orElseThrow().hasServerAcceptanceInformation()).isFalse();
				assertThat(failure.getSubmissionReceipt().orElseThrow().getAcceptedRecipients()).isEmpty();
			}
		}
	}

	@Test
	public void testSimpleBatch_sendEmails_usesSingleTransportConnection() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final List<Integer> activeConnectionsDuringCallbacks = new ArrayList<>();

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
					activeConnectionsDuringCallbacks.add(transportState.activeConnections.get());
					outcomes.add(outcome);
				}).build())
				.buildMailer()) {
			mailer.sync().sendMailsInSimpleBatch(Arrays.asList(
					createBatchEmail("First batch email", "first@example.com"),
					createBatchEmail("Second batch email", "second@example.com")));
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(2);
		assertThat(transportState.sentMessages.get(0).getSubject()).isEqualTo("First batch email");
		assertThat(transportState.sentMessages.get(1).getSubject()).isEqualTo("Second batch email");
		assertThat(transportState.sentRecipients.get(0)).extracting(Address::toString).containsExactly("first@example.com");
		assertThat(transportState.sentRecipients.get(1)).extracting(Address::toString).containsExactly("second@example.com");
		assertThat(activeConnectionsDuringCallbacks).containsExactly(1, 1);
		assertThat(outcomes).extracting(outcome -> outcome.getSubmissionReceipt().orElseThrow().getAcceptedRecipients())
				.containsExactly(Arrays.asList("first@example.com"), Arrays.asList("second@example.com"));
	}

	@Test
	public void testSimpleBatch_oauth2Provider_resolvesOnceForSharedConnection() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final Session session = createCountingTransportSession();
		session.getProperties().setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
		session.getProperties().setProperty("mail.smtp.user", "user@example.com");
		final CountingTransportState transportState = getCountingTransportState(session);
		final AtomicInteger providerCalls = new AtomicInteger();
		final OAuth2AccessTokenProvider provider = () -> "token-" + providerCalls.incrementAndGet();

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withOAuth2AccessTokenProvider(provider)
				.buildMailer()) {
			mailer.sync().sendMailsInSimpleBatch(Arrays.asList(
					createBatchEmail("First batch email", "first@example.com"),
					createBatchEmail("Second batch email", "second@example.com")));
		}

		assertThat(providerCalls).hasValue(1);
		assertThat(transportState.connectedPasswords).containsExactly("token-1");
		assertThat(transportState.sentMessages).hasSize(2);
	}

	@Test
	public void testOpenConnection_sendEmails_allowsCallerCheckpointingBetweenSends() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final List<String> markedSent = new ArrayList<>();

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			mailer.withOpenConnection(sender -> {
				sender.sendMail(createBatchEmail("First database email", "first@example.com"));
				markedSent.add("first");

				sender.sendMail(createBatchEmail("Second database email", "second@example.com"));
				markedSent.add("second");
			});
		}

		assertThat(markedSent).containsExactly("first", "second");
		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(2);
		assertThat(transportState.sentMessages.get(0).getSubject()).isEqualTo("First database email");
		assertThat(transportState.sentMessages.get(1).getSubject()).isEqualTo("Second database email");
	}

	@Test
	public void testOpenConnection_oauth2Provider_resolvesOnceForSharedConnection() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final Session session = createCountingTransportSession();
		session.getProperties().setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
		session.getProperties().setProperty("mail.smtp.user", "user@example.com");
		final CountingTransportState transportState = getCountingTransportState(session);
		final AtomicInteger providerCalls = new AtomicInteger();
		final OAuth2AccessTokenProvider provider = () -> "token-" + providerCalls.incrementAndGet();

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withOAuth2AccessTokenProvider(provider)
				.buildMailer()) {
			mailer.withOpenConnection(sender -> {
				sender.sendMail(createBatchEmail("First database email", "first@example.com"));
				sender.sendMail(createBatchEmail("Second database email", "second@example.com"));
			});
		}

		assertThat(providerCalls).hasValue(1);
		assertThat(transportState.connectedPasswords).containsExactly("token-1");
		assertThat(transportState.sentMessages).hasSize(2);
	}

	@Test
	public void testOpenConnection_sendMail_returnsSmtpServerResponses() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final List<MailSubmissionReceipt> receipts = new ArrayList<>();

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			mailer.withOpenConnection(sender -> {
				receipts.add(sender.sendMail(createBatchEmail("First database email", "first@example.com")));
				receipts.add(sender.sendMail(createBatchEmail("Second database email", "second@example.com")));
			});
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(2);
		assertThat(receipts).hasSize(2);
		assertThat(receipts).extracting(MailSubmissionReceipt::isAcceptedForAtLeastOneRecipient).containsExactly(true, true);
		assertThat(receipts.get(0).getAcceptedRecipients()).containsExactly("first@example.com");
		assertThat(receipts.get(1).getAcceptedRecipients()).containsExactly("second@example.com");
		assertThat(receipts.get(0).getSmtpResponse().get().getResponse()).isEqualTo("250 queued as simple-java-mail-test-1");
		assertThat(receipts.get(1).getSmtpResponse().get().getResponse()).isEqualTo("250 queued as simple-java-mail-test-2");
	}

	@Test
	public void testOpenConnection_observesEachSendBeforeReturningWhileSharedTransportRemainsOpen() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final List<MailSubmissionReceipt> receipts = new ArrayList<>();
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final List<Integer> activeConnectionsDuringCallbacks = new ArrayList<>();

		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
					activeConnectionsDuringCallbacks.add(transportState.activeConnections.get());
					outcomes.add(outcome);
				}).build())
				.buildMailer()) {
			mailer.withOpenConnection(sender -> {
				receipts.add(sender.sendMail(createBatchEmail("First observed email", "first@example.com")));
				assertThat(outcomes).hasSize(1);
				assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipts.get(0));

				receipts.add(sender.sendMail(createBatchEmail("Second observed email", "second@example.com")));
				assertThat(outcomes).hasSize(2);
				assertThat(outcomes.get(1).getSubmissionReceipt()).containsSame(receipts.get(1));
			});
		}

		assertThat(activeConnectionsDuringCallbacks).containsExactly(1, 1);
		assertThat(transportState.activeConnections).hasValue(0);
		assertThat(transportState.connectCount).hasValue(1);
		assertThat(transportState.closeCount).hasValue(1);
		assertThat(outcomes).extracting(MailSendOutcome::isSuccessful).containsExactly(true, true);
	}

	@Test
	public void testOpenConnection_partialFailureExposesTheSameSubmissionException() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);
		final SendFailedException providerFailure = new SendFailedException("partial failure", null,
				new Address[]{new jakarta.mail.internet.InternetAddress("accepted@example.com")},
				new Address[]{new jakarta.mail.internet.InternetAddress("unsent@example.com")}, null);
		transportState.failNextSend(providerFailure, 450, "450 recipient temporarily unavailable");

		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (Mailer mailer = simpleJavaMail.mailerBuilder(session)
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
				.buildMailer()) {
			try {
				mailer.withOpenConnection(sender -> sender.sendMail(
						createBatchEmail("Open partial email", "accepted@example.com", "unsent@example.com")));
				throw new AssertionError("Expected open-connection submission to fail");
			} catch (final MailSubmissionException failure) {
				assertThat(failure.getCause()).isSameAs(providerFailure);
				assertThat(failure.getStatus()).isEqualTo(MailSubmissionStatus.PARTIALLY_ACCEPTED);
				assertThat(failure.getSubmissionReceipt().orElseThrow().getAcceptedRecipients()).containsExactly("accepted@example.com");
				assertThat(failure.getSubmissionReceipt().orElseThrow().getValidUnsentRecipients()).containsExactly("unsent@example.com");
				assertThat(outcomes).singleElement().satisfies(outcome -> {
					assertThat(outcome.getFailure()).containsSame(failure);
					assertThat(outcome.getSubmissionReceipt()).containsSame(failure.getSubmissionReceipt().orElseThrow());
				});
			}
		}
	}

	@Test
	public void testOpenConnection_sendEmails_propagatesCallerCheckedException() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final IOException checkpointFailure = new IOException("database unavailable");
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			assertThatThrownBy(() -> mailer.withOpenConnection(sender -> {
						sender.sendMail(createBatchEmail("First database email", "first@example.com"));
						throw checkpointFailure;
					}))
					.isSameAs(checkpointFailure);
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(1);
	}

	@Test
	public void testOpenConnection_sendEmails_propagatesCallerRuntimeException() throws Exception {
		simpleJavaMail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

		final IllegalStateException checkpointFailure = new IllegalStateException("database unavailable");
		final Session session = createCountingTransportSession();
		final CountingTransportState transportState = getCountingTransportState(session);

		try (Mailer mailer = simpleJavaMail.mailerBuilder(session).buildMailer()) {
			assertThatThrownBy(() -> mailer.withOpenConnection(sender -> {
						sender.sendMail(createBatchEmail("First database email", "first@example.com"));
						throw checkpointFailure;
					}))
					.isSameAs(checkpointFailure);
		}

		assertThat(transportState.connectCount.get()).isEqualTo(1);
		assertThat(transportState.closeCount.get()).isEqualTo(1);
		assertThat(transportState.sentMessages).hasSize(1);
	}

	@Test
	public void testOpenConnection_sendEmails_rejectsCustomMailer() throws Exception {
		final CustomMailer customMailerMock = mock(CustomMailer.class);

		try (Mailer mailer = getMailerWithCustomMailer(customMailerMock)) {
			assertThatThrownBy(() -> mailer.withOpenConnection(sender -> {
			}))
					.isInstanceOf(MailException.class)
					.hasMessageContaining("custom mailer");
		}
	}

	@Test
	public void testSimpleBatch_sendEmails_usesCustomMailer() {
		final Email email = EmailHelper.createDummyEmailBuilder(true, false, false, true, false, false).buildEmail();
		final CustomMailer customMailerMock = mock(CustomMailer.class);

		getMailerWithCustomMailer(customMailerMock).sync().sendMailsInSimpleBatch(Arrays.asList(email, email));

		verify(customMailerMock, times(2)).sendMessage(any(OperationalConfig.class), any(Session.class), any(Email.class), any(MimeMessage.class));
		verifyNoMoreInteractions(customMailerMock);
	}

	@Test
	public void testCustomMailer_testConnection() {
		final CustomMailer customMailerMock = mock(CustomMailer.class);

		getMailerWithCustomMailer(customMailerMock).sync().testConnection();

		verify(customMailerMock).testConnection(any(OperationalConfig.class), any(Session.class));
		verifyNoMoreInteractions(customMailerMock);
	}

	private Mailer getMailerWithCustomMailer(final CustomMailer customMailerMock) {
		return createConfiguredMailerBuilder(false, "", null)
				.withProperty("mail.host", "localhost")
				.withCustomMailer(customMailerMock)
				.buildMailer();
	}

	private static Session createCountingTransportSession() throws MessagingException {
		final Properties properties = new Properties();
		properties.setProperty("mail.host", "localhost");
		properties.put(COUNTING_TRANSPORT_STATE_KEY, new CountingTransportState());
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "localhost");
		final Session session = Session.getInstance(properties);
		final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", CountingTransport.class.getName(), "Simple Java Mail", "test");
		session.addProvider(provider);
		session.setProvider(provider);
		return session;
	}

	private static CountingTransportState getCountingTransportState(final Session session) {
		return (CountingTransportState) session.getProperties().get(COUNTING_TRANSPORT_STATE_KEY);
	}

	private static Email createBatchEmail(final String subject, final String... recipients) {
		return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
				.from("sender@example.com")
				.withRecipients(EmailHelper.parsedRecipients(null, false, TO, recipients))
				.withSubject(subject)
				.withPlainText("Simple batch body")
				.buildEmail();
	}

	public static class CountingTransport extends SMTPTransport {
		private final CountingTransportState state;
		private int lastReturnCode = -1;
		@Nullable private String lastServerResponse;

		public CountingTransport(final Session session, final URLName urlName) {
			super(session, urlName);
			state = getCountingTransportState(session);
		}

		@Override
		protected boolean protocolConnect(final String host, final int port, final String user, final String password) {
			state.connectCount.incrementAndGet();
			state.activeConnections.incrementAndGet();
			state.connectedPasswords.add(password);
			return true;
		}

		@Override
		public void sendMessage(final Message message, final Address[] addresses)
				throws MessagingException {
			if (state.nextFailure != null) {
				lastReturnCode = state.nextFailureReturnCode;
				lastServerResponse = state.nextFailureResponse;
				final MessagingException failure = state.nextFailure;
				state.nextFailure = null;
				throw failure;
			}
			state.sentMessages.add((MimeMessage) message);
			state.sentRecipients.add(addresses);
			lastReturnCode = 250;
			lastServerResponse = "250 queued as simple-java-mail-test-" + state.sentMessages.size();
		}

		@Override
		public synchronized void close() {
			state.closeCount.incrementAndGet();
			state.activeConnections.decrementAndGet();
			setConnected(false);
		}

		@Override
		public synchronized int getLastReturnCode() {
			return lastReturnCode;
		}

		@Override
		public synchronized String getLastServerResponse() {
			return lastServerResponse;
		}
	}

	private static final class CountingTransportState {
		private final AtomicInteger connectCount = new AtomicInteger();
		private final AtomicInteger closeCount = new AtomicInteger();
		private final AtomicInteger activeConnections = new AtomicInteger();
		private final List<String> connectedPasswords = new CopyOnWriteArrayList<>();
		private final List<MimeMessage> sentMessages = new CopyOnWriteArrayList<>();
		private final List<Address[]> sentRecipients = new CopyOnWriteArrayList<>();
		@Nullable private volatile MessagingException nextFailure;
		private volatile int nextFailureReturnCode = -1;
		@Nullable private volatile String nextFailureResponse;

		private void failNextSend(@NotNull final MessagingException failure, final int returnCode, @Nullable final String response) {
			nextFailure = failure;
			nextFailureReturnCode = returnCode;
			nextFailureResponse = response;
		}
	}

	public static MailerRegularBuilder<?> createFullyConfiguredMailerBuilder(final boolean authenticateProxy, final String prefix, @Nullable final TransportStrategy transportStrategy) {
		return createFullyConfiguredMailerBuilder(SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()), authenticateProxy, prefix, transportStrategy);
	}

	private MailerRegularBuilder<?> createConfiguredMailerBuilder(final boolean authenticateProxy, final String prefix, @Nullable final TransportStrategy transportStrategy) {
		return createFullyConfiguredMailerBuilder(simpleJavaMail, authenticateProxy, prefix, transportStrategy);
	}

	private static MailerRegularBuilder<?> createFullyConfiguredMailerBuilder(final SimpleJavaMail configuredMail, final boolean authenticateProxy, final String prefix,
			@Nullable final TransportStrategy transportStrategy) {
		MailerRegularBuilder<?> mailerBuilder = configuredMail.mailerBuilder()
				.withSMTPServer(prefix + "smtp host", 25, prefix + "username smtp", prefix + "password smtp")
				.withTlsConfig(TlsConfig.builder().verifyingServerIdentity(true).build())
				.withDebugConfig(SessionDebugConfig.builder().withEnabled(true).build());

		if (transportStrategy != null) {
			mailerBuilder.withTransportStrategy(transportStrategy);
		}

		if (transportStrategy == SMTP_TLS) {
			if (authenticateProxy) {
				mailerBuilder
						.withProxyConfig(mailerBuilder.getProxyConfig().toBuilder().withHost(prefix + "proxy host").withPort(1080).withUsername(prefix + "username proxy").withPassword(prefix + "password proxy").build());
			} else {
				mailerBuilder.withProxyConfig(mailerBuilder.getProxyConfig().toBuilder().withHost(prefix + "proxy host").withPort(1080).build());
			}
		} else if (transportStrategy == SMTPS) {
			mailerBuilder.withProxyConfig(mailerBuilder.getProxyConfig().toBuilder().clearProxy().build());
		}

		return mailerBuilder
				.withProperty("extra1", prefix + "value1")
				.withProperty("extra2", prefix + "value2");
	}

	private static void assertSecureTLSDefaults(final TransportStrategy transportStrategy, final String propertyPrefix) {
		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder().withSMTPServer("host", 25)
				.withTransportStrategy(transportStrategy)
				.buildMailer();

		assertThat(mailer.getOperationalConfig().isTrustAllSSLHost()).isFalse();
		assertThat(mailer.getOperationalConfig().getSslHostsToTrust()).isEmpty();
		assertThat(mailer.getSession().getProperty(propertyPrefix + ".ssl.trust")).isNull();
		assertThat(mailer.getSession().getProperty(propertyPrefix + ".ssl.checkserveridentity")).isEqualTo("true");
	}
}
