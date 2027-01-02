package org.simplejavamail.mailer.internal;

import com.sanctionco.jmail.EmailValidator;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.AsyncQueueSnapshot;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.MailDeliveryRoutePreview;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSendResultObserver;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.OpenConnectionCallback;
import org.simplejavamail.api.mailer.SendReservationBuilder;
import org.simplejavamail.api.mailer.SmtpProbe;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ProxyConfig;
import org.simplejavamail.api.mailer.config.ServerConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.converter.internal.mimemessage.SpecializedMimeMessageProducer;
import org.simplejavamail.email.internal.InternalEmail;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.smime.FactorySmimeRuntime;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.PropertyDiagnosticText;
import org.simplejavamail.internal.util.concurrent.AsyncOperationHelper;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.MailerHelper;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;
import org.simplejavamail.mailer.internal.util.SmtpAuthenticator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_OAUTH2;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.internal.config.ConfigurationSnapshot.locksOf;
import static org.simplejavamail.internal.util.MiscUtil.valueNullOrEmpty;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;
import static org.simplejavamail.internal.util.Preconditions.verifyNonnull;

/**
 * @see Mailer
 * @see SpecializedMimeMessageProducer
 */
public class MailerImpl implements Mailer {

    private static final Logger LOGGER = LoggerFactory.getLogger(MailerImpl.class);
	static final String SESSION_OWNER = "org.simplejavamail.internal.mailerOwner";
	// Properties can call back into construction, even between checking and writing the marker.
	// Only the identity set's own add/remove hold its lock, never application code.
	private static final Set<Properties> SESSION_OWNER_CHANGES = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
	// If even restoring the marker fails, remember just this Properties identity without retaining the caller's Session.
	private static final List<WeakReference<Properties>> FAILED_OWNER_RELEASES = new ArrayList<>();

	/**
	 * Used to actually send the email. This session can come from being passed in the default constructor, or made by <code>Mailer</code> directly.
	 */
	@NotNull
	private final Session session;

	/**
	 * @see OperationalConfig
	 */
	@NotNull
	private final OperationalConfig operationalConfig;

	/**
	 * @see org.simplejavamail.api.mailer.MailerGenericBuilder#withEmailValidator(EmailValidator)
	 */
	@NotNull
	private final EmailGovernance emailGovernance;
	
	/**
	 * @see org.simplejavamail.api.mailer.MailerRegularBuilder#withTransportStrategy(TransportStrategy)
	 */
	@Nullable
	private final TransportStrategy transportStrategy;
	
	/**
	 * @see org.simplejavamail.api.mailer.MailerRegularBuilder#withSMTPServer(String, Integer, String, String)
	 */
	@Nullable
	private final ServerConfig serverConfig;
	
	/**
	 * @see org.simplejavamail.api.mailer.MailerRegularBuilder#withProxy(String, Integer, String, String)
	 */
	@NotNull
	private final ProxyConfig proxyConfig;

	@NotNull
	private final MailSendObserverNotifier mailSendObserverNotifier;
	private final MailSendOperations mailSendOperations;
	private final CapacityDispatcher capacityDispatcher;
	private final RehearsalSessionContext rehearsalSessionContext;
	private final MailSendRateLimiter sendingLimits;
	private final FactoryMailerRuntime.Definition definition;
	private final FactorySmimeRuntime smimeRuntime;
	@Nullable private final MailerImpl failoverMailer;
	private final boolean ownsFailoverMailer;
	private final DestinationConnectionObserver connectionObserver;
	@Nullable private final BatchModule poolModule;
	private final SessionOwner sessionOwner = new SessionOwner(this);

	private final Sync synchronousView = new SynchronousView();
	private final Async asynchronousView = new AsynchronousView();
	private final Capacity capacityView = new CapacityView();

	@Nullable private volatile ShutdownAttempt shutdownAttempt;

	/** Reserve all live allowance rules before constructing the validated owned route. */
	static MailerImpl construct(final ValidatedMailerPlan plan) {
		final ConstructionAttempt attempt = ConstructionAttempt.reserve(plan);
		try {
			final MailerImpl mailer = constructNode(plan, attempt);
			attempt.activatePools();
			if (mailer.failoverMailer() != null) {
				for (MailerImpl participant = mailer; participant != null; participant = participant.failoverMailer()) {
					participant.definition().recovery.enableCoordinatedFailover();
				}
			}
			attempt.commit();
			return mailer;
		} catch (Throwable failure) {
			throw attempt.abort(failure);
		}
	}

	private static MailerImpl constructNode(final ValidatedMailerPlan plan, final ConstructionAttempt attempt) {
		final ResolvedMailerConfiguration resolved = plan.getConfiguration();
		final CapturedMailerInputs inputs = resolved.getInputs();
		final MailerOperationalSettings settings = resolved.getOperational();
		final ConstructionAllowance allowance = attempt.nodes.get(plan);
		final MailerImpl child = plan.getNamedChild() == null ? inputs.getBorrowedFailover() : constructNode(plan.getNamedChild(), attempt);
		final ExecutorService executor;
		if (settings.getExecutorService() == null) {
			allowance.ownedExecutor = settings.createOwnedExecutor();
			executor = allowance.ownedExecutor;
		} else {
			executor = settings.getExecutorService();
		}
		final OperationalConfig operational = settings.createOperationalConfig(resolved.getSessionSettings(), executor);
		allowance.notifier = bindObserverNotifier(inputs, settings);
		return new MailerImpl(plan.getConnection().serverConfig(), inputs.isRegularMailer() ? resolved.getSessionSettings().getTransportStrategy() : null,
				resolved.getGovernance(), verifyNonnull(resolved.getSessionSettings().getProxyConfig()), plan.getConnection().targetSession(), operational,
				null, inputs.isOpportunisticTLS(), allowance, inputs.getDefinition(), child, plan.getNamedChild() != null,
				plan.getConnection(), inputs.getSmimeRuntime());
	}

	/** Captures observer registrations and binds the already-resolved telemetry permission; no progress dispatcher is started here. */
	private static MailSendObserverNotifier bindObserverNotifier(final CapturedMailerInputs inputs, final MailerOperationalSettings settings) {
		final var telemetry = settings.getTelemetryConfig();
		return MailSendObserverNotifier.builder()
				.handlers(inputs.getHandlers())
				.handlersFactory(inputs.getHandlersFactory())
				.idGenerator(inputs.getIdGenerator())
				.loggingOnly(settings.isTransportModeLoggingOnly())
				.telemetry(MailSendTelemetryRecorder.bind(telemetry.getIntegration(),
						Boolean.TRUE.equals(telemetry.getEnabled()),
						Boolean.TRUE.equals(telemetry.getSmtpEndpointAttributes())))
				.build();
	}


	MailerImpl(@Nullable ServerConfig serverConfig, @Nullable TransportStrategy transportStrategy, @NotNull EmailGovernance emailGovernance,
			@NotNull ProxyConfig proxyConfig, @Nullable Session session, @NotNull OperationalConfig operationalConfig) {
		this(serverConfig, transportStrategy, emailGovernance, proxyConfig, session, operationalConfig, null, true);
	}

	MailerImpl(@Nullable ServerConfig serverConfig, @Nullable TransportStrategy transportStrategy, @NotNull EmailGovernance emailGovernance,
			@NotNull ProxyConfig proxyConfig, @Nullable Session session, @NotNull OperationalConfig operationalConfig, final boolean opportunisticTLS) {
		this(serverConfig, transportStrategy, emailGovernance, proxyConfig, session, operationalConfig, null, opportunisticTLS);
	}

	MailerImpl(@Nullable ServerConfig serverConfig, @Nullable TransportStrategy transportStrategy, @NotNull EmailGovernance emailGovernance,
			@NotNull ProxyConfig proxyConfig, @Nullable Session session, @NotNull OperationalConfig operationalConfig,
			@Nullable final MailSendResultObserver mailSendResultObserver, final boolean opportunisticTLS) {
		this(serverConfig, transportStrategy, emailGovernance, proxyConfig, session, operationalConfig,
				mailSendResultObserver, opportunisticTLS, ConstructionAllowance.standalone(operationalConfig), null,
				null, false, null, null);
	}

	private MailerImpl(@Nullable ServerConfig serverConfig, @Nullable TransportStrategy transportStrategy, @NotNull EmailGovernance emailGovernance,
			@NotNull ProxyConfig proxyConfig, @Nullable Session session, @NotNull OperationalConfig operationalConfig,
			@Nullable final MailSendResultObserver resultObserver, final boolean opportunisticTLS,
			@NotNull final ConstructionAllowance allowance, @Nullable final FactoryMailerRuntime.Definition definition,
			@Nullable final MailerImpl failoverMailer, final boolean ownsFailoverMailer,
			@Nullable final ValidatedConnectionPlan preparedPlan, @Nullable final FactorySmimeRuntime smimeRuntime) {
		this.failoverMailer = failoverMailer;
		this.ownsFailoverMailer = ownsFailoverMailer;
		this.serverConfig = serverConfig;
		this.transportStrategy = transportStrategy;
		this.emailGovernance = emailGovernance;
		this.proxyConfig = proxyConfig;
		final boolean ownsSession = session == null;
		try {
			final SimpleJavaMailConfig factoryConfig = emailGovernance instanceof EmailGovernanceImpl
					? ((EmailGovernanceImpl) emailGovernance).configuration() : ConfigLoader.builder().load();
			this.definition = definition != null ? definition : new FactoryMailerRuntime.Definition(null, ConfigLoader.builder().load());
			this.smimeRuntime = smimeRuntime != null ? smimeRuntime : new FactorySmimeRuntime(factoryConfig);
			if (preparedPlan == null) {
				allowance.notifier = new MailSendObserverNotifier(resultObserver, operationalConfig.isTransportModeLoggingOnly());
			}
			final MailerSessionSettings sessionSettings = preparedPlan == null
					? MailerSessionSettings.fromOperationalConfig(operationalConfig, transportStrategy) : preparedPlan.settings();
			if (!ownsSession) { SessionBasedEmailToMimeMessageConverter.verifySessionCanBeConfigured(session, !locksOf(factoryConfig).isEmpty()); }
			final Properties baseline = ownsSession
					? mailSessionProperties(serverConfig, checkNonEmptyArgument(transportStrategy, "transportStrategy"), opportunisticTLS)
					: preparedPlan == null ? SessionPropertyObservation.snapshot(session.getProperties()) : null;
			final ValidatedConnectionPlan applicationPlan = preparedPlan == null
					? ValidatedConnectionPlan.validateApplication(factoryConfig, serverConfig, proxyConfig, session, baseline, operationalConfig, sessionSettings, ownsSession)
					: preparedPlan;
			if (ownsSession) { session = createOwnedSession(serverConfig, transportStrategy, sessionSettings.finalProperties(baseline, operationalConfig.getProperties())); }
			this.session = session;
			this.operationalConfig = operationalConfig;
			this.poolModule = usesSmtpConnection() && ModuleLoader.batchModuleAvailable() ? ModuleLoader.loadBatchModule() : null;
			final TransportStrategy effectiveTransportStrategy = sessionSettings.getTransportStrategy();
			final PinnedConnection pinning = applicationPlan.suppliedPinning();
			final LockedSmtpConfiguration lockedSmtpConfiguration = new LockedSmtpConfiguration(factoryConfig, serverConfig, proxyConfig,
					operationalConfig, effectiveTransportStrategy, sessionSettings.copyEffectiveProperties(), pinning);
			this.mailSendObserverNotifier = verifyNonnull(allowance.notifier);
			this.mailSendOperations = new MailSendOperations(operationalConfig);
			this.rehearsalSessionContext = new RehearsalSessionContext(session, SESSION_OWNER, mailSendOperations);
			this.capacityDispatcher = new CapacityDispatcher(this);
			this.sendingLimits = allowance.reservation.limiter();
			allowance.mailer = this;
			allowance.ownsSession = ownsSession;
			claimSessionOwnership();
			applicationPlan.verifyClaimedBaseline(session);
			applicationPlan.verifyAuthenticatedSocksProvider(session);
			allowance.applied = applicationPlan.changes().capture(session, !ownsSession, pinning);
			allowance.applied.apply(operationalConfig.getDebugConfig(),
					new SessionBasedEmailToMimeMessageConverter(session, operationalConfig, emailGovernance, lockedSmtpConfiguration));
			finishSendingSessionConfiguration(lockedSmtpConfiguration, ownsSession, sessionSettings);
			this.connectionObserver = new DestinationConnectionObserver(this.definition.recovery, mailSendOperations,
					describeDestination(this.definition, serverConfig), backgroundConnectionPermission(lockedSmtpConfiguration.pinning()));
			if (supportsPoolCapacity()) {
				allowance.registration = preparePoolRegistration();
			}
			if (preparedPlan == null) {
				allowance.attempt.activatePools();
				allowance.attempt.commit();
			}
		} catch (Throwable failure) {
			// A recursively prepared node shares the outer constructor's rollback owner.
			if (preparedPlan == null) { throw allowance.attempt.abort(failure); }
			throw failure;
		}
	}

	/** Owns provisional allowance rules and construction effects until the complete route succeeds. */
	private static final class ConstructionAttempt {
		private final Map<ValidatedMailerPlan, ConstructionAllowance> nodes = new java.util.IdentityHashMap<>();
		private final List<ConstructionAllowance> allowances = new ArrayList<>();
		private boolean finished;

		private static ConstructionAttempt reserve(final ValidatedMailerPlan plan) {
			final ConstructionAttempt attempt = new ConstructionAttempt();
			try {
				attempt.reserveNode(plan);
				return attempt;
			} catch (Throwable failure) {
				throw attempt.abort(failure);
			}
		}

		private void reserveNode(final ValidatedMailerPlan plan) {
			final CapturedMailerInputs inputs = plan.getConfiguration().getInputs();
			final MailerOperationalSettings settings = plan.getConfiguration().getOperational();
			final ConstructionAllowance allowance = new ConstructionAllowance(this, inputs.getSendingLimits().reserve(
					inputs.getDefinition().name == null ? null : inputs.getDefinition().privateAllowance,
					settings.getRateLimitGroup(), settings.getMessageRateLimit(), settings.getRecipientRateLimit(), settings.isRateLimitBurstsAllowed()));
			allowances.add(allowance);
			nodes.put(plan, allowance);
			if (plan.getNamedChild() != null) { reserveNode(plan.getNamedChild()); }
		}

		/** A registration can start network work immediately. Prepare every Session first, then register children first as before. */
		private void activatePools() {
			for (int index = allowances.size() - 1; index >= 0; index--) {
				final ConstructionAllowance node = allowances.get(index);
				if (node.registration != null) {
					// Even a partially published registration needs retirement if activation throws.
					node.poolRegistrationBegun = true;
					node.registration.activate();
				}
			}
		}

		/** Application callbacks can escape with an undeclared checked exception even during rollback. */
		private RuntimeException abort(final Throwable failure) {
			final Throwable primary = constructionFailure(failure);
			rollback(primary);
			return propagate(primary);
		}

		private void commit() {
			if (finished) { return; }
			for (ConstructionAllowance allowance : allowances) { allowance.reservation.commit(); allowance.applied = null; }
			finished = true;
		}

		private void rollback(final Throwable failure) {
			if (finished) { return; }
			finished = true;
			boolean resourcesRetired = true;
			for (ConstructionAllowance allowance : allowances) {
				allowance.resourcesRetired = allowance.retireResources(failure);
				resourcesRetired &= allowance.resourcesRetired;
			}
			for (ConstructionAllowance allowance : allowances) {
				try {
					if (resourcesRetired && allowance.mailer != null) {
						if (allowance.applied == null || allowance.applied.restore(failure)) {
							allowance.mailer.releaseSessionOwnership(allowance.ownsSession);
						}
					}
				} catch (Throwable cleanup) { suppress(failure, cleanup); }
				try { if (allowance.resourcesRetired) { allowance.reservation.abort(); } }
				catch (Throwable cleanup) { suppress(failure, cleanup); }
			}
		}
	}

	private static final class ConstructionAllowance {
		private final ConstructionAttempt attempt;
		private final FactorySendingLimits.Reservation reservation;
		@Nullable private ExecutorService ownedExecutor;
		@Nullable private MailSendObserverNotifier notifier;
		@Nullable private MailerImpl mailer;
		@Nullable private SessionConfigurationChanges.Applied applied;
		@Nullable private BatchModule.PreparedRegistration registration;
		private boolean ownsSession;
		private boolean poolRegistrationBegun;
		private boolean resourcesRetired;

		private ConstructionAllowance(final ConstructionAttempt attempt, final FactorySendingLimits.Reservation reservation) {
			this.attempt = attempt;
			this.reservation = reservation;
		}

		private static ConstructionAllowance standalone(final OperationalConfig settings) {
			final ConstructionAttempt attempt = new ConstructionAttempt();
			final ExecutorService owned = settings.isExecutorServiceIsUserProvided() ? null : settings.getExecutorService();
			try {
				final var reservation = new FactorySendingLimits().reserve(null, settings.getRateLimitGroup(),
						settings.getMessageRateLimit(), settings.getRecipientRateLimit(), settings.isRateLimitBurstsAllowed());
				final ConstructionAllowance allowance = new ConstructionAllowance(attempt, reservation);
				allowance.ownedExecutor = owned;
				attempt.allowances.add(allowance);
				return allowance;
			} catch (Throwable failure) {
				// The supplied executor can already belong to this constructor before a reservation exists.
				final Throwable primary = constructionFailure(failure);
				try { if (owned != null) { owned.shutdown(); } }
				catch (Throwable cleanup) { suppress(primary, cleanup); }
				throw propagate(primary);
			}
		}

		private boolean retireResources(final Throwable failure) {
			if (mailer != null) { return mailer.retireConstructionResources(poolRegistrationBegun, failure); }
			boolean retired = true;
			try { if (ownedExecutor != null) { ownedExecutor.shutdown(); } }
			catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
			try { if (notifier != null) { notifier.closeProgress(); } }
			catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
			return retired;
		}
	}

	private static Throwable constructionFailure(final Throwable failure) {
		return failure instanceof RuntimeException || failure instanceof Error ? failure
				: new MailerException(MailFailureKind.CONFIGURATION, "Could not finish setting up the Mailer.", failure);
	}

	private static RuntimeException propagate(final Throwable failure) {
		if (failure instanceof Error) { throw (Error) failure; }
		return (RuntimeException) failure;
	}

	private static void suppress(final Throwable primary, final Throwable cleanup) {
		if (primary != cleanup) { primary.addSuppressed(cleanup); }
	}

	private static String describeDestination(final FactoryMailerRuntime.Definition definition, @Nullable final ServerConfig serverConfig) {
		if (definition.name != null) {
			return definition.name;
		}
		if (serverConfig != null && serverConfig.getHost() != null) {
			return serverConfig.getHost();
		}
		return "unnamed SMTP configuration";
	}

	/** Reserve before configuration: another constructor must not replace the converter, proxy route or selected governance. */
	private void claimSessionOwnership() {
		final Properties properties = session.getProperties();
		synchronized (properties) {
			if (!SESSION_OWNER_CHANGES.add(properties)) { throw sessionAlreadyOwned(); }
			try {
				if (failedOwnerRelease(properties) || properties.containsKey(SESSION_OWNER)) { throw sessionAlreadyOwned(); }
				properties.put(SESSION_OWNER, sessionOwner);
			} finally {
				SESSION_OWNER_CHANGES.remove(properties);
			}
		}
	}

	private static boolean failedOwnerRelease(final Properties properties) {
		synchronized (FAILED_OWNER_RELEASES) {
			FAILED_OWNER_RELEASES.removeIf(reference -> reference.get() == null);
			for (WeakReference<Properties> reference : FAILED_OWNER_RELEASES) {
				if (reference.get() == properties) { return true; }
			}
			return false;
		}
	}

	private static IllegalArgumentException sessionAlreadyOwned() {
		return new IllegalArgumentException("This Session or its Properties object already belongs to another Mailer, "
				+ "which may still be building or shutting down. Sharing it would mix their email defaults, overrides and connection settings. "
				+ "Reuse the existing Mailer, or create a fresh Session with independent Properties copied from your original SMTP settings. "
				+ "If you do not need a custom Session, call this factory's mailerBuilder() without supplying one.");
	}

	/** Only completed cleanup can retire this owner; failed/rejected construction must never retire somebody else's converter. */
	private void releaseSessionOwnership() { releaseSessionOwnership(true); }

	private void releaseSessionOwnership(final boolean retireConverter) {
		final Properties properties = session.getProperties();
		synchronized (properties) {
			// A rejected nested build has no claim to undo.
			if (!SESSION_OWNER_CHANGES.add(properties)) { return; }
			try {
				if (properties.get(SESSION_OWNER) == sessionOwner) {
					if (retireConverter) { SessionBasedEmailToMimeMessageConverter.unprimeSession(session); }
					removeSessionOwner(properties);
				}
			} finally {
				SESSION_OWNER_CHANGES.remove(properties);
			}
		}
	}

	private void removeSessionOwner(final Properties properties) {
		try {
			properties.remove(SESSION_OWNER);
		} catch (Throwable failure) {
			// A custom remove can throw after deleting the marker. Unresolved cleanup retains ownership.
			try { properties.putIfAbsent(SESSION_OWNER, sessionOwner); }
			catch (Throwable cleanup) {
				synchronized (FAILED_OWNER_RELEASES) { FAILED_OWNER_RELEASES.add(new WeakReference<>(properties)); }
				suppress(failure, cleanup);
			}
			throw failure;
		}
	}

	private void finishSendingSessionConfiguration(final LockedSmtpConfiguration lockedSmtpConfiguration, final boolean ownsSession,
			final MailerSessionSettings settings) {
		if (operationalConfig.getCustomMailer() == null) {
			lockedSmtpConfiguration.verifySelected(lockedSmtpConfiguration, session);
		}
		if (ownsSession && operationalConfig.getCustomMailer() == null) {
			try {
				if (proxyConfig.requiresProxy() && !proxyConfig.requiresAuthentication()) {
					MailTransportLifecycleResolver.configureOwnedSession(session, InetSocketAddress.createUnresolved(
							verifyNonnull(proxyConfig.getRemoteProxyHost()), verifyNonnull(proxyConfig.getRemoteProxyPort())));
				} else {
					MailTransportLifecycleResolver.configureOwnedSession(session);
				}
				// The provider can install its managed transport and socket factories only on an owned Session.
				lockedSmtpConfiguration.finishOwnedTlsSetup(session, settings);
				// Provider initialization must not silently replace a value supplied by a configuration lock.
				lockedSmtpConfiguration.verifySelected(lockedSmtpConfiguration, session);
			} catch (MessagingException failure) {
				throw new MailerException("Couldn't set up the SMTP transport while building the Mailer. "
						+ "Check the cause and your Jakarta Mail provider dependencies.", failure);
			}
		}
	}

	/** Resource retirement precedes restoration and release for every node of the failed owned route. */
	private boolean retireConstructionResources(final boolean poolRegistrationBegun, final Throwable failure) {
		boolean retired = true;
		try { if (!operationalConfig.isExecutorServiceIsUserProvided()) { operationalConfig.getExecutorService().shutdown(); } }
		catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
		try { mailSendOperations.shutdown().get(); }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); suppress(failure, interrupted); retired = false; }
		catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
		try { mailSendObserverNotifier.closeProgress(); }
		catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
		try { if (poolRegistrationBegun) { closeConnectionPools().get(); } }
		catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); suppress(failure, interrupted); retired = false; }
		catch (Throwable cleanup) { suppress(failure, cleanup); retired = false; }
		return retired;
	}

	FactoryMailerRuntime.Definition definition() {
		return definition;
	}

	/**
	 * Rejects a contradictory override before proxy/pool setup; caller-owned Sessions and custom transports keep their existing ownership.
	 *
	 * @see org.simplejavamail.api.mailer.MailerRegularBuilder#buildMailer()
	 */
	static void validateImplicitTlsOAuth2Protocol(@Nullable final TransportStrategy transportStrategy, @NotNull final Properties additionalProperties) {
		if (transportStrategy == TransportStrategy.SMTPS_OAUTH2) {
			final Object protocolOverride = additionalProperties.get("mail.transport.protocol");
			if (protocolOverride != null && !"smtps".equals(protocolOverride)) {
				throw new MailerException("SMTPS_OAUTH2 requires implicit TLS, but mail.transport.protocol changes the smtps transport. "
						+ "Remove that override or set it to smtps so the access token is sent only over implicit TLS.");
			}
		}
	}

	static void validateMandatoryStartTls(@Nullable final TransportStrategy transportStrategy, @NotNull final Properties additionalProperties) {
		if (transportStrategy != SMTP_TLS && transportStrategy != SMTP_OAUTH2) {
			return;
		}
		// Only direct entries are applied. Angus accepts Boolean true or the untrimmed, case-insensitive string "true".
		final Object requiredOverride = additionalProperties.get("mail.smtp.starttls.required");
		if (requiredOverride == null || Boolean.TRUE.equals(requiredOverride)
				|| requiredOverride instanceof String && "true".equalsIgnoreCase((String) requiredOverride)) {
			return;
		}
		final String correction = transportStrategy == SMTP_OAUTH2
				? "Remove that override so the access token is sent only after TLS succeeds."
				: "Remove that override to require TLS, or choose TransportStrategy.SMTP if you want opportunistic TLS.";
		throw new MailerException(transportStrategy + " requires STARTTLS, but mail.smtp.starttls.required disables it. " + correction);
	}

	/**
	 * Instantiates and configures the {@link Session} instance. Delegates resolving transport protocol specific properties to the given {@link
	 * TransportStrategy} in two ways: <ol> <li>request an initial property list which the strategy may pre-populate</li> <li>by requesting the
	 * property names according to the respective transport protocol it handles (for the host property for example it would be
	 * <em>"mail.smtp.host"</em> for SMTP and <em>"mail.smtps.host"</em> for SMTPS)</li> </ol>
	 * <p>
	 * This method creates the baseline Session. Mailer construction separately resolves explicit connection declarations, applies the accepted
	 * Session settings under exclusive ownership and configures the resolved proxy route.
	 *
	 * @param serverConfig      Remote SMTP server details.
	 * @param transportStrategy The transport protocol strategy enum that actually handles the session configuration. Session configuration meaning
	 *                          setting the right properties for the appropriate transport type (i.e. <em>"mail.smtp.host"</em> for SMTP,
	 *                          <em>"mail.smtps.host"</em> for SMTPS).
	 *
	 * @return A fully configured <code>Session</code> instance complete with transport protocol settings.
	 * @see TransportStrategy#generateProperties()
	 * @see TransportStrategy#propertyNameHost()
	 * @see TransportStrategy#propertyNamePort()
	 * @see TransportStrategy#propertyNameUsername()
	 * @see TransportStrategy#propertyNameAuthenticate()
	 */
	@NotNull
	public static Session createMailSession(@Nullable final ServerConfig serverConfig, @NotNull final TransportStrategy transportStrategy) {
		final Properties properties = mailSessionProperties(serverConfig, transportStrategy, true);
		OAuth2AccessTokenResolver.validateConfiguration(properties, new Properties(), transportStrategy, null);
		return createOwnedSession(serverConfig, transportStrategy, properties);
	}

	@NotNull
    static Properties mailSessionProperties(@Nullable final ServerConfig serverConfig, @NotNull final TransportStrategy transportStrategy,
			final boolean opportunisticTLS) {
		final Properties props = transportStrategy.generateProperties();
		if (transportStrategy == SMTP) {
			LOGGER.debug("Opportunistic TLS mode {} for SMTP plain protocol.", opportunisticTLS ? "enabled" : "disabled");
			if (!opportunisticTLS) {
				props.remove("mail.smtp.starttls.enable");
				props.remove("mail.smtp.starttls.required");
			}
		}

		if (serverConfig != null) {
			props.put(transportStrategy.propertyNameHost(), serverConfig.getHost());
			props.put(transportStrategy.propertyNamePort(), String.valueOf(serverConfig.getPort()));
			if (serverConfig.getUsername() != null) {
				props.put(transportStrategy.propertyNameUsername(), serverConfig.getUsername());
			}
			// https://archive.ph/VkrwH (https://www.tutorialspoint.com/javamail_api/javamail_api_smtp_servers.htm)
			if (serverConfig.getCustomSSLFactoryInstance() != null) {
				props.put(transportStrategy.propertyNameSSLSocketFactory(), serverConfig.getCustomSSLFactoryInstance());
			} else if (serverConfig.getCustomSSLFactoryClass() != null) {
				props.put(transportStrategy.propertyNameSSLSocketFactoryClass(), serverConfig.getCustomSSLFactoryClass());
			}

			if (serverConfig.getPassword() != null) {
				if (!OAuth2AccessTokenResolver.isOAuth2Transport(transportStrategy)) {
					props.put(transportStrategy.propertyNameAuthenticate(), "true");
				} else {
					props.put(TransportStrategy.OAUTH2_TOKEN_PROPERTY, serverConfig.getPassword());
				}
			}
		}
		return props;
	}

	/** Construct only after validation, with final constructor-consumed values and quiet debug bootstrap. */
	private static Session createOwnedSession(@Nullable final ServerConfig serverConfig, final TransportStrategy strategy,
			final Properties properties) {
		final boolean directDebug = properties.containsKey("mail.debug");
		final Object rawDebug = properties.get("mail.debug");
		properties.setProperty("mail.debug", "false");
		try {
			return Session.getInstance(properties, serverConfig != null && serverConfig.getPassword() != null
					&& !OAuth2AccessTokenResolver.isOAuth2Transport(strategy) ? new SmtpAuthenticator(serverConfig) : null);
		} finally {
			if (directDebug) { properties.put("mail.debug", rawDebug); }
			else { properties.remove("mail.debug"); }
		}
	}


	private BatchModule.PreparedRegistration preparePoolRegistration() {
		final Supplier<String> tokenSource = OAuth2AccessTokenResolver.captureAccessTokenProvider(session);
		return requireNonNull(poolModule().prepareRegistration(operationalConfig, operationalConfig.getClusterKey(),
				session, sendingLimits, connectionObserver, tokenSource));
	}

	MailSendOperations operations() {
		return mailSendOperations;
	}

	MailSendAdmission requireAdmission() {
		if (!ownsMailSendExecutor()) {
			throw new IllegalStateException("Your executor controls admission. Use the built-in executor to check or reserve a place.");
		}
		return ((MailSendExecutor) operationalConfig.getExecutorService()).admission;
	}

	boolean supportsPoolCapacity() {
		return poolModule != null;
	}

	/** The module that owns this Mailer's registration also owns every observation of it. */
	BatchModule poolModule() {
		return requireNonNull(poolModule, "This Mailer has no SMTP pool");
	}

	/** @see Mailer#sync() */
	@Override
	@NotNull
	public Sync sync() {
		return synchronousView;
	}

	/** @see Mailer#async() */
	@Override
	@NotNull
	public Async async() {
		return asynchronousView;
	}

	/** @see Mailer#capacity() */
	@Override
	@NotNull
	public Capacity capacity() {
		return capacityView;
	}

	/** @see Mailer.Sync#testConnection() */
	private void testConnectionSynchronously() {
		try (var interruption = new SmtpProbeRequest.Interruption()) {
			withConnectionCheck("testing", List.of(), interruption, () -> {
				new TestConnectionClosure(operationalConfig, session).run();
				return null;
			});
		}
	}

	/** @see Mailer.Async#testConnection() */
	private CompletableFuture<Void> testConnectionAsynchronously() {
		return scheduleConnectionCheck("testing", () -> {
			testConnectionSynchronously();
			return null;
		});
	}

	private void ensureConnectionTestAllowed(final String action) {
		if (mailSendOperations.isClosing()) {
			throw new ConnectionCheckClosed(action);
		}
	}

	/** An all-route report can distinguish retirement from a failure in the provider. */
	static final class ConnectionCheckClosed extends IllegalStateException {
		private static final long serialVersionUID = 1L;

		private ConnectionCheckClosed(final String action) {
			super("This Mailer is shutting down. Build a new Mailer before " + action + " another connection.");
		}
	}

	// Serialize checks without blocking admission or shutdown on network I/O. Only a check
	// that actually starts owns a scope, including on an application executor.
	<T> T withConnectionCheck(final String action, final List<MailerImpl> stages,
			final SmtpProbeRequest.Interruption interruption, final Supplier<T> check) {
		ensureConnectionTestAllowed(action);
		MailSendOperations.rejectNestedConnectionCheck();
		synchronized (mailSendOperations.connectionCheckLock) {
			// The check lock and the destination's active count have separate monitors.
			// Only after both waits can we admit the exchange on the captured path.
			try (MailSendOperations.Scope scope = mailSendOperations.tryOpenScope()) {
				// Thread.isInterrupted() can call close() on an application thread. Only an admitted check holds up shutdown.
				final boolean interrupted = scope == null ? interruption.observe() : mailSendOperations.withinOperation(interruption::observe);
				if (interrupted) {
					throw new CancellationException("The connection check was interrupted while waiting for this Mailer.");
				}
				if (scope == null) {
					throw new ConnectionCheckClosed(action);
				}
				for (MailerImpl stage : stages) {
					stage.ensureConnectionTestAllowed(action);
				}
				return mailSendOperations.withinOperation(() -> {
					SessionBasedEmailToMimeMessageConverter.verifySelectedSession(session, session, interruption::read);
					interruption.observe();
					return check.get();
				});
			}
		}
	}

	/** Keep an all-route check alive without holding this Mailer’s check lock during a peer’s network calls. */
	<T> T inspectAllRoutes(final Supplier<T> inspection) {
		MailSendOperations.rejectNestedConnectionCheck();
		try (MailSendOperations.Scope scope = mailSendOperations.tryOpenScope()) {
			if (scope == null) {
				throw new ConnectionCheckClosed("probing");
			}
			return mailSendOperations.withinOperation(inspection);
		}
	}

	<T> CompletableFuture<T> scheduleConnectionCheck(final String action, final Supplier<T> check) {
		try {
			ensureConnectionTestAllowed(action);
			// As with a send, the thread factory or executor can call back into close() during handoff.
			return mailSendOperations.withinOperation(() ->
					MailSendExecutor.submitConnectionCheck(operationalConfig.getExecutorService(), check));
		} catch (RuntimeException failure) {
			return failedConnectionCheckAdmission(failure);
		}
	}

	/** Maps only scheduling rejection; failures from the actual connection work are already captured by its future. */
	private static <T> CompletableFuture<T> failedConnectionCheckAdmission(final RuntimeException failure) {
		return AsyncOperationHelper.failedFuture(failure instanceof RejectedExecutionException
				? new MailSendRejectedException(AsyncQueueRejectionReason.EXECUTOR_REJECTED, failure) : failure);
	}

	/**
	 * @see Mailer.Sync#sendMail(Email)
	 */
	@NotNull
	private MailSubmissionReceipt sendMailSynchronously(final Email userProvidedEmail) {
		final Email checkedEmail = verifyNonnull(userProvidedEmail);
		final MailSendAttempt attempt = mailSendObserverNotifier.beginAttempt(checkedEmail);
		final MailSendOperation<MailSubmissionReceipt> operation = mailSendOperations.beginEmail(attempt);
		attempt.readyForAdmission();
		return operation.executeSync(() -> executeEmailSend(checkedEmail, attempt, operation));
	}

	/**
	 * @see Mailer.Async#sendMail(Email)
	 */
	@NotNull
	MailSubmission sendMailAsynchronously(final Email userProvidedEmail, @Nullable final MailSendAdmission.Place place) {
		final Email checkedEmail = verifyNonnull(userProvidedEmail);
		final MailSubmissionImpl.Snapshot outcome = new MailSubmissionImpl.Snapshot();
		final MailSendAttempt attempt;
		final MailSendOperation<MailSubmissionReceipt> operation;
		try {
			attempt = mailSendObserverNotifier.beginSubmission(checkedEmail, outcome);
			attempt.diagnostics().useAsyncScheduling();
			operation = mailSendOperations.beginAsyncEmail(attempt);
		} catch (final RuntimeException failure) {
			return new MailSubmissionImpl(AsyncOperationHelper.failedFuture(failure), () -> { }, outcome);
		}
		attempt.readyForAdmission();
		operation.schedule(() -> executeEmailSend(checkedEmail, attempt, operation), place, attempt);
		return new MailSubmissionImpl(operation.completion(), operation.control()::requestCancellation, outcome);
	}

	private void validateDeadlineSupport() {
		validateDeadlineSupport(operationalConfig.getMailSendTimeout() != null);
	}

	private void validateDeadlineSupport(final boolean deadlineConfigured) {
		if (deadlineConfigured && !operationalConfig.isTransportModeLoggingOnly()) {
			if (operationalConfig.getCustomMailer() != null) {
				throw new MailerException("Don't configure a total send timeout when using CustomMailer: Simple Java Mail can't stop its sending code. "
						+ "Handle timeouts in your CustomMailer instead. If the timeout comes from configuration you can't change, "
						+ "call resetMailSendTimeout() on the builder to disable it.");
			}
			MailTransportLifecycleResolver.requireAbortSupport(session);
		}
	}

	@NotNull
	private MailSubmissionReceipt executeEmailSend(final Email originalEmail, final MailSendAttempt attempt,
			final MailSendOperation<MailSubmissionReceipt> operation) {
		final MailSendControl control = operation.control();
		attempt.started();
		try {
			final ReadyMailSend ready = new MailConnectionRoute<>(this, attempt, control,
					(destination, selected, stages) -> ReadyMailSend.prepare(this, destination, selected, stages, originalEmail, attempt, control)).execute();
			if (!ready.supportsAutomaticRetry()) {
				return ready.sendAndClose();
			}
			try {
				return operation.executeRetrying(ready.retryingSubmission(mailSendOperations.replayBudget()));
			} catch (RuntimeException | Error failure) {
				// The route already owns a connection. Even failure while constructing the continuation must retire that ownership.
				ready.closeAfterFailure(failure);
				throw failure;
			}
		} catch (RuntimeException failure) {
			throw attempt.translateSubmissionFailure(control, failure);
		}
	}

	MailSendReplayBudget replayBudget() { return mailSendOperations.replayBudget(); }

	static MailerImpl selectedOwner(final Session selectedSession) {
		final MailerImpl owner = selectedOwnerOrNull(selectedSession);
		if (owner == null) {
			throw new MailerException("The selected pool connection has no owning Simple Java Mail Mailer. "
					+ "Register cluster members through mailerBuilder() so their email settings and resource lifetimes can be honored.");
		}
		return owner;
	}

    /** Direct internal MIME-converter construction can be unowned; routed pool selection still requires selectedOwner(). */
    @Nullable
    static MailerImpl selectedOwnerOrNull(final Session selectedSession) {
        final Object owner = selectedSession.getProperties().get(SESSION_OWNER);
        return owner instanceof SessionOwner ? ((SessionOwner) owner).mailer : null;
    }

	/** Session diagnostics must not recursively render the Mailer and its Session, or expose this runtime owner's configuration. */
	private static final class SessionOwner {
		private final MailerImpl mailer;

		private SessionOwner(final MailerImpl mailer) {
			this.mailer = mailer;
		}

		@Override
		public String toString() {
			return "Simple Java Mail sending context";
		}
	}

	/** Ordinary templates belong only to the selected member; the initiating Mailer's mandatory message locks still travel with the send. */
	Email prepareSelectedEmail(final Email originalEmail, final MailerImpl destination, final List<MailerImpl> stages) {
		verifySelectedCustomMailerLockCompatibility(destination, stages);
		final Email governedEmail = applySelectedEmailGovernance(originalEmail, destination, stages);
		final Email lockedEmail = applyTraversedMessageLocks(governedEmail, destination, stages);
		validateSelectedEmail(lockedEmail, destination);
		return lockedEmail;
	}

	private void verifySelectedCustomMailerLockCompatibility(final MailerImpl destination, final List<MailerImpl> stages) {
		if (destination.operationalConfig.getCustomMailer() != null) {
			for (MailerImpl stage : stages) {
				LockedEmailConfiguration.verifyCustomMailerCompatibility(stage.definition.config);
			}
		}
	}

	private Email applySelectedEmailGovernance(final Email originalEmail, final MailerImpl destination, final List<MailerImpl> stages) {
		final InternalEmail internalEmail = InternalEmail.requireInternalEmail(originalEmail);
		if (internalEmail.isExactEml() || !(destination.emailGovernance instanceof EmailGovernanceImpl)) {
			return internalEmail.prepareForConversion(destination.emailGovernance);
		}
		return ((EmailGovernanceImpl) destination.emailGovernance)
				.produceEmailApplyingDefaultsAndOverrides(originalEmail, additionalLockOwners(destination, stages));
	}

	private static List<EmailGovernanceImpl> additionalLockOwners(final MailerImpl destination, final List<MailerImpl> stages) {
		final List<EmailGovernanceImpl> additionalLockOwners = new ArrayList<>();
		for (final MailerImpl stage : stages) {
			if (stage != destination && stage.emailGovernance instanceof EmailGovernanceImpl) {
				additionalLockOwners.add((EmailGovernanceImpl) stage.emailGovernance);
			}
		}
		return additionalLockOwners;
	}

	private Email applyTraversedMessageLocks(final Email governedEmail, final MailerImpl destination, final List<MailerImpl> stages) {
		Email lockedEmail = governedEmail;
		// The selected destination already applied its locks with its own governance; earlier owners contribute locks only.
		for (MailerImpl stage : stages) {
			if (destination != stage && stage.emailGovernance instanceof EmailGovernanceImpl) {
				lockedEmail = ((EmailGovernanceImpl) stage.emailGovernance).applyLocksToPreparedEmail(lockedEmail);
			}
		}
		return lockedEmail;
	}

	private void validateSelectedEmail(final Email email, final MailerImpl destination) {
		InternalEmail.requireInternalEmail(email).validateForSending(destination.emailGovernance,
				destination.operationalConfig.isClientValidationWarningsOnly());
	}

	<T> T withDelegatedOperation(final Supplier<T> work) {
		try (MailSendOperations.Scope ignored = mailSendOperations.openScope()) {
			return mailSendOperations.withinOperation(work);
		}
	}

	MailSendOperations.Scope retainDelegatedScope() {
		return mailSendOperations.retainCurrentScope();
	}

	<T> T withinDelegatedExecution(final Supplier<T> work) {
		return mailSendOperations.withinOperation(work);
	}

	SendingAllowance sendingAllowance() {
		return sendingLimits;
	}

	DestinationConnectionObserver connectionObserver() {
		return connectionObserver;
	}

	void validateSelectedDestination(final boolean deadlineConfigured) {
		validateDeadlineSupport(deadlineConfigured);
		SessionBasedEmailToMimeMessageConverter.verifySelectedSession(session, session);
	}



	@Nullable
	MailerImpl failoverMailer() {
		return failoverMailer;
	}

	boolean usesSmtpConnection() {
		return !operationalConfig.isTransportModeLoggingOnly() && operationalConfig.getCustomMailer() == null;
	}

	private BooleanSupplier backgroundConnectionPermission(@Nullable final PinnedConnection pinning) {
		// Authenticated proxy setup remains foreground-only. Avoid retaining the Mailer in the pool callback.
		if (!usesSmtpConnection() || proxyConfig.requiresProxy() && proxyConfig.requiresAuthentication()) { return () -> false; }
		return pinning == null ? () -> true : pinning::allowsBackgroundSetup;
	}

	@Nullable
	String logicalHost() {
		if (serverConfig != null) { return serverConfig.getHost(); }
		final String protocol = session.getProperty("mail.transport.protocol");
		return protocol == null ? null : session.getProperty("mail." + protocol + ".host");
	}

	@Nullable
	Integer logicalPort() {
		if (serverConfig != null) {
			return MailSendDiagnosticsRecorder.knownPort(serverConfig.getPort());
		}
		final String protocol = session.getProperty("mail.transport.protocol");
		if (protocol == null) { return null; }
		final String propertyName = "mail." + protocol + ".port";
		final Integer port = ConnectionPropertyValues.integerValue(
				ConnectionPropertyValues.visibleValue(session.getProperties(), propertyName));
		return MailSendDiagnosticsRecorder.knownPort(port);
	}

	SelectedPoolTransport connectionCandidate(final MailSendControl control, @Nullable final Runnable onCapacityWait) {
		control.checkStopped();
		return poolModule().selectAvailableTransport(operationalConfig.getClusterKey(), control,
				candidate -> PoolCapacity.canServe(candidate, this), onCapacityWait);
	}

	BatchModule.CandidateSelection connectionCandidates(final MailSendControl control, final PoolCapacity.Selection eligibility,
			@Nullable final Runnable onCapacityWait, final long spentSelectingNanos) {
		control.checkStopped();
		final BatchModule batch = poolModule();
		final UUID cluster = operationalConfig.getClusterKey();
		try (PoolCapacityWatch watch = new PoolCapacityWatch(this, batch.poolEligibilitySignal(cluster))) {
			return batch.selectTransportCandidates(cluster, control, eligibility, () -> {
				if (onCapacityWait != null) {
					onCapacityWait.run();
				}
				watch.wakeSelectorOnRecovery(eligibility.policy, eligibility.remaining);
			}, spentSelectingNanos);
		}
	}

	/**
	 * @see Mailer#withOpenConnection(OpenConnectionCallback)
	 */
	@Override
	public final <E extends Exception> void withOpenConnection(@NotNull final OpenConnectionCallback<E> openConnectionCallback) throws E {
		val checkedOpenConnectionCallback = verifyNonnull(openConnectionCallback);
		validateDeadlineSupport();
		try (MailSendOperations.Scope ignored = mailSendOperations.openScope()) {
			if (usesSmtpConnection() && failoverMailer != null) {
				new FailoverSharedSends(this, mailSendOperations, mailSendObserverNotifier).withOpenConnection(checkedOpenConnectionCallback);
				return;
			}
			// Supplied Session properties can call close() before the connection callback starts.
			mailSendOperations.withinOperation(() -> SessionBasedEmailToMimeMessageConverter.verifySelectedSession(session, session));
			new SendMailsWithOpenConnectionClosure<>(operationalConfig, session, checkedOpenConnectionCallback, this::prepareEmailForSending,
					mailSendObserverNotifier, operationalConfig.isTransportModeLoggingOnly(), mailSendOperations, sendingLimits)
					.runOpenConnectionCallback();
		}
	}

	/** @see Mailer.Sync#sendMailsInSimpleBatch(Iterable) */
	private void sendSimpleBatchSynchronously(final Iterable<Email> emails) {
		final Iterable<Email> checkedEmails = verifyNonnull(emails);
		final MailSendTelemetryBridge.CapturedContext telemetry = mailSendObserverNotifier.captureTelemetryContext();
		final MailSendOperation<Void> operation = mailSendOperations.begin(unused -> { }, failure -> { });
		operation.observeWith(telemetry);
		operation.executeSync(() -> {
			sendSimpleBatch(checkedEmails, operation.control());
			return null;
		});
	}

	/** @see Mailer.Async#sendMailsInSimpleBatch(Iterable) */
	private MailSend<Void> sendSimpleBatchAsynchronously(final Iterable<Email> emails) {
		final Iterable<Email> checkedEmails = verifyNonnull(emails);
		final MailSendTelemetryBridge.CapturedContext telemetry = mailSendObserverNotifier.captureTelemetryContext();
		final MailSendOperation<Void> operation;
		try {
			operation = mailSendOperations.beginAsync(unused -> { }, failure -> { });
			operation.observeWith(telemetry);
		} catch (final RuntimeException failure) {
			return new MailSend<>(AsyncOperationHelper.failedFuture(failure), () -> { });
		}
		operation.schedule(() -> {
			sendSimpleBatch(checkedEmails, operation.control());
			return null;
		});
		return operation.handle();
	}

	private void sendSimpleBatch(@NotNull final Iterable<Email> emails, final MailSendControl control) {
		if (usesSmtpConnection() && failoverMailer != null) {
			new FailoverSharedSends(this, mailSendOperations, mailSendObserverNotifier).sendBatch(emails, control);
			return;
		}
		validateDeadlineSupport();
		SessionBasedEmailToMimeMessageConverter.verifySelectedSession(session, session);
		new SendMailsInSimpleBatchClosure(operationalConfig, session, emails, this::prepareEmailForSending, mailSendObserverNotifier,
				operationalConfig.isTransportModeLoggingOnly(), control, sendingLimits)
				.run();
	}

	@NotNull
	private Email prepareEmailForSending(final Email userProvidedEmail) {
		return InternalEmail.requireInternalEmail(verifyNonnull(userProvidedEmail)).prepareForSending(
				emailGovernance, operationalConfig.isClientValidationWarningsOnly());
	}

	/** @see Mailer#previewDeliveryEnvelope(Email) */
	@Override
	@NotNull
	public SmtpDeliveryEnvelope previewDeliveryEnvelope(final Email email) {
		return previewDeliveryRoutes(email).getCommonDeliveryEnvelope().orElseThrow(() ->
				new MailerException(MailFailureKind.PREPARATION, "The routes differ or could not all be inspected. "
						+ "Use previewDeliveryRoutes(email) to check each destination.", null));
	}

	/** @see Mailer#previewDeliveryRoutes(Email) */
	@Override
	@NotNull
	public MailDeliveryRoutePreview previewDeliveryRoutes(final Email email) {
		verifyNonnull(email);
		return new MailDeliveryRoutePreviewImpl(DeliveryRoute.preview(this, email));
	}

	/** Use the same lock owners as sending, without choosing a connection or converting content. */
	Email deliveryMetadata(final Email original, final List<MailerImpl> stages, final SmtpProbeRequest.Interruption interruption) {
		verifySelectedCustomMailerLockCompatibility(this, stages);
		final Email selected = ((EmailGovernanceImpl) emailGovernance)
				.previewDelivery(original, additionalLockOwners(this, stages));
		final Email governed = applyTraversedMessageLocks(selected, this, stages);
		interruption.observe();
		if (InternalEmail.requireInternalEmail(governed).isExactEml()) {
			validateSelectedEmail(governed, this);
		} else {
			MailerHelper.validateForInspection(governed, emailGovernance.getEmailValidator(),
					operationalConfig.isClientValidationWarningsOnly(), interruption::observe);
		}
		interruption.observe();
		return governed;
	}

	SmtpDeliveryEnvelope intendedEnvelope(final Email metadata, final SessionPropertyReader reader) throws MessagingException {
		return SessionBasedEmailToMimeMessageConverter.deliveryEnvelope(metadata,
				EmailSendingAllowance.resolveIntendedRecipients(metadata, rehearsalSessionContext.capture(reader)));
	}

	/**
	 * @see Mailer#rehearse(Email)
	 */
	@Override
	@NotNull
	public MailRehearsal rehearse(@NotNull final Email email) throws MailException {
		return rehearse(email, true);
	}

	/**
	 * @see Mailer#rehearse(Email, boolean)
	 */
	@Override
	@NotNull
	public MailRehearsal rehearse(@NotNull final Email email, final boolean processSecurityAndValidateSize) throws MailException {
		return EmailPreparation.rehearse(verifyNonnull(email), rehearsalSessionContext.capture(), emailGovernance,
				operationalConfig.isClientValidationWarningsOnly(), operationalConfig.isLegacySmtpContentSupportEnabled(),
				processSecurityAndValidateSize, smimeRuntime);
	}

    FactorySmimeRuntime smimeRuntime() { return smimeRuntime; }

	/**
	 * @see Mailer#validate(Email)
	 */
	@Override
	public void validate(@NotNull final Email email)
			throws MailException {
		rehearse(email);
	}

	/**
	 * @see Mailer#validate(Email, boolean)
	 */
	@Override
	public void validate(@NotNull final Email email, final boolean processSecurityAndValidateSize)
			throws MailException {
		rehearse(email, processSecurityAndValidateSize);
	}

	/**
	 * @see Mailer#closeAsync()
	 */
	@Override
	public CompletableFuture<Void> closeAsync() {
		final ShutdownAttempt attempt;
		synchronized (mailSendOperations.admissionMonitor()) {
			if (shutdownAttempt != null) { return shutdownAttempt.completion.copy(); }
			attempt = new ShutdownAttempt();
			mailSendOperations.sealAdmission();
			shutdownAttempt = attempt;
		}
		if (mailSendOperations.onBorrowedWorker()) {
			// A second borrower may have to wait for this worker to launch cleanup.
			mailSendOperations.withinOperation(owner ->
					owner == mailSendOperations && shutdownAttempt == attempt && attempt.launcher != null, () -> {
				launchShutdown(attempt);
				return null;
			});
		} else {
			launchShutdown(attempt);
		}
		return attempt.completion.copy();
	}

	private void launchShutdown(final ShutdownAttempt attempt) {
		Error captureFailure = null;
		try {
			rehearsalSessionContext.freezeForShutdown();
		} catch (Error failure) {
			captureFailure = failure;
		}
		final CompletableFuture<Void> worker;
		try {
			mailSendOperations.shutdown();
			// Other Mailers can stop considering this member before its last connection returns.
			definition.recovery.signalCapacityChange();
			capacityDispatcher.close();
			worker = CompletableFuture.runAsync(() -> drainExecutorAndCloseConnectionPools(attempt), this::startShutdownThread);
		} catch (RuntimeException | Error initiationFailure) {
			// Admission stays sealed. A later caller may retry only a launch that never started cleanup.
			synchronized (mailSendOperations.admissionMonitor()) { shutdownAttempt = null; }
			attempt.completion.completeExceptionally(shutdownFailure("Unable to start Mailer cleanup", initiationFailure));
			if (captureFailure == null) { throw initiationFailure; }
			if (initiationFailure != captureFailure) { captureFailure.addSuppressed(initiationFailure); }
			throw captureFailure;
		} finally {
			attempt.launcher = null;
		}
		worker.whenComplete((ignored, failure) -> {
			if (failure == null) { attempt.completion.complete(null); }
			else { attempt.completion.completeExceptionally(failure); }
		});
		if (captureFailure != null) { throw captureFailure; }
	}

	// Both copy() and runAsync() would otherwise format the caller's throwable while settling the future.
	private static CompletionException shutdownFailure(final String message, final Throwable failure) {
		return failure instanceof CompletionException ? (CompletionException) failure : new CompletionException(message, failure);
	}

	private static final class ShutdownAttempt {
		private final CompletableFuture<Void> completion = new CompletableFuture<>();
		@Nullable private volatile Thread launcher = Thread.currentThread();
		@Nullable private volatile Thread worker;

		boolean wouldWaitForSelf() {
			return Thread.currentThread() == launcher || Thread.currentThread() == worker;
		}
	}

	private void drainExecutorAndCloseConnectionPools(final ShutdownAttempt attempt) {
		attempt.worker = Thread.currentThread();
		try {
			// Accepted operations may still be parked for retry. Keep their executor open until every logical operation has finished.
			mailSendOperations.awaitShutdown();
			// Reporting is not part of graceful draining. Discard pending progress without waiting for an application callback or executor.
			mailSendObserverNotifier.closeProgress();
			if (!operationalConfig.isExecutorServiceIsUserProvided()) { operationalConfig.getExecutorService().shutdown(); }
			while (!operationalConfig.isExecutorServiceIsUserProvided() && !operationalConfig.getExecutorService().awaitTermination(1, TimeUnit.DAYS)) {
				// Graceful shutdown retains accepted work; a capacity timeout is not a send timeout.
			}
			closeOwnedConnectionResources();
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new CompletionException("Mailer cleanup was interrupted", interrupted);
		} catch (ExecutionException failure) {
			throw new CompletionException("Mailer cleanup failed", failure.getCause());
		} catch (RuntimeException | Error failure) {
			throw shutdownFailure("Mailer cleanup failed", failure);
		} finally {
			attempt.worker = null;
		}
	}

	private void closeOwnedConnectionResources() throws InterruptedException, ExecutionException {
		try {
			closeConnectionPools().get();
		} catch (InterruptedException | ExecutionException | RuntimeException | Error failure) {
			try {
				closeOwnedFailoverMailer();
			} catch (InterruptedException | ExecutionException | RuntimeException | Error cleanupFailure) {
				failure.addSuppressed(cleanupFailure);
			}
			throw failure;
		}
		closeOwnedFailoverMailer();
		rehearsalSessionContext.awaitLiveCopies();
		releaseSessionOwnership();
	}

	private void closeOwnedFailoverMailer() throws InterruptedException, ExecutionException {
		if (ownsFailoverMailer && failoverMailer != null) {
			failoverMailer.close();
		}
	}

	private void startShutdownThread(final Runnable cleanup) {
		// Leave the common pool available for application callbacks.
		mailSendOperations.serviceThreads(() -> "Simple Java Mail graceful shutdown").newThread(cleanup).start();
	}

	private Future<Void> closeConnectionPools() {
		if (supportsPoolCapacity()) {
			return poolModule().shutdownConnectionPools(session);
		}
		return CompletableFuture.completedFuture(null);
	}

	@Override
	public String toString() {
		return "MailerImpl {"
				+ "\n\tserverConfig=" + serverConfig
				+ ",\n\ttransportStrategy=" + transportStrategy
				+ ",\n\tproxyConfig=" + proxyConfig
				+ ",\n\toperationalConfig=" + operationalConfig
				+ ",\n\temailGovernance=" + emailGovernance
				+ ",\n\tsession=" + PropertyDiagnosticText.render(session.getProperties())
				+ "\n}";
	}

	/**
	 * @see Mailer#getSession()
	 */
	@Override
	public Session getSession() {
		return session;
	}

	/**
	 * @see Mailer#getServerConfig()
	 */
	@Override
	@Nullable
	public ServerConfig getServerConfig() {
		return this.serverConfig;
	}

	/**
	 * @see Mailer#getTransportStrategy()
	 */
	@Override
	@Nullable
	public TransportStrategy getTransportStrategy() {
		return this.transportStrategy;
	}

	/**
	 * @see Mailer#getProxyConfig()
	 */
	@Override
	@NotNull
	public ProxyConfig getProxyConfig() {
		return this.proxyConfig;
	}

	/**
	 * @see Mailer#getOperationalConfig()
	 */
	@Override
	@NotNull
	public OperationalConfig getOperationalConfig() {
		return operationalConfig;
	}

	/** @see Mailer#getAsyncQueueSnapshot() */
	@Override
	@NotNull
	public Optional<AsyncQueueSnapshot> getAsyncQueueSnapshot() {
		return ownsMailSendExecutor()
				? Optional.of(((MailSendExecutor) operationalConfig.getExecutorService()).snapshot()) : Optional.empty();
	}

	boolean ownsMailSendExecutor() {
		return mailSendOperations.ownsMailSendExecutor();
	}

	/**
	 * @see Mailer#getEmailGovernance()
	 */
	@Override
	@NotNull
	public EmailGovernance getEmailGovernance() {
		return emailGovernance;
	}

	/**
	 * @see Mailer#close()
	 */
	@Override
	public void close() throws ExecutionException, InterruptedException {
		if (PoolCallbackScope.isActive()) {
			// A completed drain can be observed without entering shutdown or reserving a worker.
			final ShutdownAttempt attempt = shutdownAttempt;
			if (attempt == null || !attempt.completion.isDone()) {
				throw new IllegalStateException("A connection pool callback cannot wait for Mailer shutdown. "
						+ "Call closeAsync() and return from the callback. Wait for cleanup on an independent thread.");
			}
			attempt.completion.get();
			return;
		}
		checkBlockingClose();
		try (WorkerCloseWaits.Wait ignored = mailSendOperations.beginBorrowerClose()) {
			closeAsync().get();
		}
	}

	// Closing a parent also closes its privately constructed descendants. A supplied
	// failover Mailer has a separate lifetime and must never extend this check.
	private void checkBlockingClose() {
		for (MailerImpl target = this; target != null; target = target.ownsFailoverMailer ? target.failoverMailer : null) {
			final ShutdownAttempt attempt = target.shutdownAttempt;
			if (attempt != null && attempt.wouldWaitForSelf()
					|| (attempt == null || !attempt.completion.isDone()) && target.rehearsalSessionContext.wouldBlockRetirement()
					|| target.mailSendOperations.isCurrentOperation()
					|| target.ownsMailSendExecutor() && MailSendExecutor.isCurrentWorker(target.operationalConfig.getExecutorService())) {
				throw new IllegalStateException("A Mailer operation or worker cannot wait for its own shutdown, including through "
						+ "a Mailer that owns it. Call closeAsync() and return before waiting on an independent thread.");
			}
		}
	}

	/** The view is shared. Each inspection reads live state and each listener builder holds its own choices. */
	private final class CapacityView implements Capacity {
		/** @see Mailer.Capacity#hasAsyncCapacity() */
		@Override
		public boolean hasAsyncCapacity() {
			return requireAdmission().hasCapacity();
		}

		/** @see Mailer.Capacity#hasPoolCapacity() */
		@Override
		public boolean hasPoolCapacity() {
			if (!supportsPoolCapacity()) {
				throw new IllegalStateException("This Mailer has no SMTP pool. Use the batch module with SMTP to check pool capacity.");
			}
			return !mailSendOperations.isClosing() && new PoolCapacity().inspect(MailerImpl.this).isAvailable();
		}

		/** @see Mailer.Capacity#listener() */
		@Override
		@NotNull
		public CapacityListenerBuilder listener() {
			return capacityDispatcher.builder();
		}
	}

	/** Fixed execution choices over this Mailer's existing paths; owns no resources or locks. */
	private final class SynchronousView implements Sync {
		/** @see Mailer.Sync#sendMail(Email) */
		@Override
		@NotNull
		public MailSubmissionReceipt sendMail(final Email email) {
			return sendMailSynchronously(email);
		}

		/** @see Mailer.Sync#sendMailsInSimpleBatch(Iterable) */
		@Override
		public void sendMailsInSimpleBatch(final Iterable<Email> emails) {
			sendSimpleBatchSynchronously(emails);
		}

		/** @see Mailer.Sync#testConnection() */
		@Override
		public void testConnection() {
			testConnectionSynchronously();
		}

		/** @see Mailer.Sync#probe() */
		@Override
		@NotNull
		public SmtpProbe.Sync probe() {
			return new SmtpProbeRequest.Sync(MailerImpl.this);
		}
	}

	/** Fixed execution choices over this Mailer's existing paths; owns no resources or locks. */
	private final class AsynchronousView implements Async {
		/** @see Mailer.Async#sendReservation() */
		@Override
		@NotNull
		public SendReservationBuilder sendReservation() {
			return new SendReservationBuilderImpl(MailerImpl.this);
		}

		/** @see Mailer.Async#sendMail(Email) */
		@Override
		@NotNull
		public MailSubmission sendMail(final Email email) {
			return sendMailAsynchronously(email, null);
		}

		/** @see Mailer.Async#sendMailsInSimpleBatch(Iterable) */
		@Override
		@NotNull
		public MailSend<Void> sendMailsInSimpleBatch(final Iterable<Email> emails) {
			return sendSimpleBatchAsynchronously(emails);
		}

		/** @see Mailer.Async#testConnection() */
		@Override
		@NotNull
		public CompletableFuture<Void> testConnection() {
			return testConnectionAsynchronously();
		}

		/** @see Mailer.Async#probe() */
		@Override
		@NotNull
		public SmtpProbe.Async probe() {
			return new SmtpProbeRequest.Async(MailerImpl.this);
		}
	}
}
