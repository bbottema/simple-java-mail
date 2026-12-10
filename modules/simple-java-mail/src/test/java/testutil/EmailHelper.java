package testutil;

import java.time.Duration;
import org.assertj.core.util.Lists;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.MailSendTelemetryConfig;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.config.SessionDebugOutput;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.recipient.internal.RecipientsBuilderImpl;

import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;

import static java.util.Optional.ofNullable;
import static java.util.UUID.randomUUID;
import static java.util.concurrent.Executors.newSingleThreadExecutor;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_CONNECTION_CONFLICT_POLICY;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_RATE_LIMIT_BURSTS_ALLOWED;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_MAIL_SEND_TELEMETRY_ENABLED;
import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_MAIL_SEND_TELEMETRY_SMTP_ENDPOINT_ATTRIBUTES;
import static org.simplejavamail.api.mailer.config.LoadBalancingStrategy.ROUND_ROBIN;
import static org.simplejavamail.converter.EmailConverter.emlToEmailBuilder;
import static org.simplejavamail.converter.EmailConverter.outlookMsgToEmailBuilderWithOutlookData;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;

public class EmailHelper {

	@NotNull
	public static Collection<Recipient> parsedRecipients(@Nullable String name, boolean fixedName,
			@Nullable jakarta.mail.Message.RecipientType recipientType, @NotNull String @NotNull ... oneOrMoreAddressesEach) {
		return new RecipientsBuilderImpl()
				.withRecipients(name, fixedName, recipientType, oneOrMoreAddressesEach)
				.buildRecipients();
	}

	public static EmailPopulatingBuilder readOutlookMessage(final String filePath) {
		InputStream resourceAsStream = EmailHelper.class.getClassLoader().getResourceAsStream(filePath);
		return outlookMsgToEmailBuilderWithOutlookData(checkNonEmptyArgument(resourceAsStream, "resourceAsStream")).getEmailBuilder();
	}

	public static EmailPopulatingBuilder readEmlMessage(final String filePath) {
		InputStream resourceAsStream = EmailHelper.class.getClassLoader().getResourceAsStream(filePath);
		return emlToEmailBuilder(checkNonEmptyArgument(resourceAsStream, "resourceAsStream"));
	}

	@NotNull
	@SuppressWarnings("SameParameterValue")
	public static OperationalConfig createDummyOperationalConfig(@Nullable List<String> hostsToTrust, boolean trustAllSSLHost, boolean verifyServerIdentity) {
		return createDummyOperationalConfig(
				/*0*/new Properties(),
				/*1*/0,
				/*2*/null,
				/*3*/null,
				/*4*/null,
				/*5*/10,
				/*6*/1000,
				/*7*/randomUUID(),
				/*8*/0,
				/*9*/1,
				/*10*/5000,
				/*11*/10000,
				/*12*/ROUND_ROBIN,
				/*13*/Collections.emptyMap(),
				/*14*/false,
				/*15*/false,
				/*16*/null,
				/*17*/false,
				/*18*/ofNullable(hostsToTrust).orElse(Lists.emptyList()),
				/*19*/trustAllSSLHost,
				/*20*/verifyServerIdentity,
				/*21*/newSingleThreadExecutor(),
				/*22*/false,
				/*23*/null,
				/*24*/null);
	}

	@NotNull
	@SuppressWarnings("SameParameterValue")
	public static OperationalConfig createDummyOperationalConfig(
			/*0*/@Nullable final Properties properties,
			/*1*/final int sessionTimeout,
			/*2*/@Nullable final String localBindAddress,
			/*3*/@Nullable final Integer localBindPort,
			/*4*/@Nullable final String smtpClientHostname,
			/*5*/final int threadPoolSize,
			/*6*/final int threadPoolKeepAliveTime,
			/*7*/@NotNull final UUID clusterKey,
			/*8*/final int connectionPoolCoreSize,
			/*9*/final int connectionPoolMaxSize,
			/*10*/final int connectionPoolClaimTimeoutMillis,
			/*11*/final int connectionPoolExpireAfterMillis,
			/*12*/@NotNull final LoadBalancingStrategy connectionPoolLoadBalancingStrategy,
			/*13*/@NotNull final Map<UUID, ConnectionPoolClusterConfig> connectionPoolClusterConfigs,
			/*14*/final boolean transportModeLoggingOnly,
			/*15*/final boolean debugLogging,
			/*16*/@Nullable final PrintStream debugPrinter,
			/*17*/final boolean clientValidationWarningsOnly,
			/*18*/@NotNull final List<String> sslHostsToTrust,
			/*19*/final boolean trustAllSSLHost,
			/*20*/final boolean verifyingServerIdentity,
			/*21*/@NotNull final ExecutorService executorService,
			/*22*/final boolean isExecutorServiceUserProvided,
			/*23*/@Nullable final CustomMailer customMailer,
			/*24*/@Nullable final OAuth2AccessTokenProvider oauth2AccessTokenProvider) {
		try {
			Constructor<?> constructor = Class.forName("org.simplejavamail.mailer.internal.OperationalConfigImpl").getDeclaredConstructors()[0];
			constructor.setAccessible(true);
			final SessionDebugConfig debugConfig = debugPrinter == null
					? SessionDebugConfig.builder().withEnabled(debugLogging).withOutput(SessionDebugOutput.STDOUT).build()
					: SessionDebugConfig.builder().withEnabled(debugLogging).withPrinter(debugPrinter).build();
			final Duration socketTimeout = Duration.ofMillis(sessionTimeout);
			return (OperationalConfig) constructor.newInstance(
					/*0*/properties,
					/*1*/DEFAULT_CONNECTION_CONFLICT_POLICY,
					/*2*/socketTimeout,
					/*3*/socketTimeout,
					/*4*/socketTimeout,
					/*5*/localBindAddress,
					/*6*/localBindPort,
					/*7*/smtpClientHostname,
					/*8*/false,
					/*9*/MailSendTelemetryConfig.builder().withEnabled(DEFAULT_MAIL_SEND_TELEMETRY_ENABLED)
							.withSmtpEndpointAttributes(DEFAULT_MAIL_SEND_TELEMETRY_SMTP_ENDPOINT_ATTRIBUTES).build(),
					/*10*/threadPoolSize,
					/*11*/Duration.ofMillis(threadPoolKeepAliveTime),
					/*12*/clusterKey,
					/*13*/connectionPoolCoreSize,
					/*14*/connectionPoolMaxSize,
					/*15*/Duration.ofMillis(connectionPoolClaimTimeoutMillis),
					/*16*/Duration.ofMillis(connectionPoolExpireAfterMillis),
					/*17*/null,
					/*18*/connectionPoolLoadBalancingStrategy,
					/*19*/connectionPoolClusterConfigs,
					/*20*/transportModeLoggingOnly,
					/*21*/debugConfig,
					/*22*/clientValidationWarningsOnly,
					/*23*/sslHostsToTrust,
					/*24*/trustAllSSLHost,
					/*25*/verifyingServerIdentity,
					/*26*/executorService,
					/*27*/isExecutorServiceUserProvided,
					/*28*/customMailer,
					/*29*/oauth2AccessTokenProvider,
					/*30*/new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)),
					/*31*/null,
					/*32*/null,
					/*33*/null,
					/*34*/null,
					/*35*/DEFAULT_RATE_LIMIT_BURSTS_ALLOWED,
					/*36*/null,
					/*37*/MailSendRetryPolicy.builder().build());
		} catch (ClassNotFoundException | InstantiationException | IllegalAccessException | InvocationTargetException e) {
			throw new AssertionError(e.getMessage(), e);
		}
	}
}
