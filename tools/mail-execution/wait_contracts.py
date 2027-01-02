"""Show who can end a wait and which assumptions need review when the implementation changes."""
import argparse
from collections import Counter
import hashlib
import os
from pathlib import Path
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

from boundary_evidence import DAEMON_SUITES, METHODS, PROBE_HANDOFF, PROCESS_ASSUMPTIONS, qualified_class, required_cases
from execution_trace import parse_json, require
from handoff_checks import DECISIONS, verify_compiled_decisions
from scenarios import cases, catalogs, FIXTURES

HERE = Path(__file__).resolve().parent
MODULES = HERE.parents[1] / "modules"
SOURCES = MODULES / "simple-java-mail/src/main/java/org/simplejavamail/mailer/internal"
BATCH_SOURCES = MODULES / "batch-module/src/main/java/org/simplejavamail"
CORE_SOURCES = MODULES / "core-module/src/main/java/org/simplejavamail"
ANGUS_SOURCES = MODULES / "angus-mail-provider-module/src/main/java/org/simplejavamail"
DAEMON_SOURCES = MODULES / "cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon"
SOCKS_SOURCES = MODULES / "authenticated-socks-module/src/main/java/org/simplejavamail/internal/authenticatedsockssupport/socks5client"
SOURCE_DIRECTORIES = {
    "AuthenticatedSocksSocketProvider": CORE_SOURCES / "api/internal/authenticatedsockssupport/common",
    **dict.fromkeys(("SocksSocket", "SocksAuthenticationHelper", "SocksCommandSender"), SOCKS_SOURCES),
    "MailerHelper": SOURCES.parent,
    "SmtpProbeReports": CORE_SOURCES / "internal/util",
    "ServerPublicKeyPins": CORE_SOURCES / "internal/config",
    "MailSendControl": CORE_SOURCES / "internal/util/concurrent",
    "CliCommandLineConsumerResultHandler": DAEMON_SOURCES.parent,
    **dict.fromkeys(("DaemonStartupConfiguration", "DaemonBootstrap", "DaemonIoDeadline", "DaemonMailerRegistry", "DaemonProtocol",
                     "DaemonServer", "DaemonShutdown", "DaemonStateStore", "RequestLedger"), DAEMON_SOURCES),
    "AngusProbeTransport": ANGUS_SOURCES / "internal/mailprovider/angus",
    "AngusRecipientProbe": ANGUS_SOURCES / "internal/mailprovider/angus",
    **dict.fromkeys(("AngusSmtpConnectionProbeAdapter", "ProbeInterruption", "AngusProbeTlsObserver",
                     "ManagedAngusTransport", "AngusServerPublicKeyVerifier", "AngusVerifierSupport", "AngusMailTransportLifecycleAdapter",
                     "AngusSocketFactory", "AngusSocketFactories", "AngusSslSocketFactory",
                     "AngusWriteTimeoutScheduler", "ProbeEnvelopeCommands", "AngusMailTransportAdapter"),
                    ANGUS_SOURCES / "internal/mailprovider/angus"),
    "MailSendRateLimiter": SOURCES / "ratelimit",
    "BatchSupport": BATCH_SOURCES / "internal/batchsupport",
    "BatchTransportExecutor": BATCH_SOURCES / "batch",
    "BatchTransportEngine": BATCH_SOURCES / "internal/batchsupport",
    "PoolBorrowingBudget": BATCH_SOURCES / "internal/batchsupport",
    "PoolSettings": BATCH_SOURCES / "internal/batchsupport",
    "LifecycleDelegatingTransportImpl": BATCH_SOURCES / "internal/batchsupport",
    "PoolCallbackScope": CORE_SOURCES / "api/internal/batchsupport",
    "PoolLeaseScope": CORE_SOURCES / "api/internal/batchsupport",
    "MailTransportLifecycleResolver": CORE_SOURCES / "internal/util",
    "AcquiredMailTransport": SOURCES / "util",
    "MailTransportAdapterResolver": SOURCES / "util",
    "TransportConnectionHelper": SOURCES / "util",
    "TransportRunner": SOURCES / "util",
}
ARTIFACTS = {"jakarta.mail-api", "angus-mail", "smtp-connection-pool", "clustered-object-pool", "generic-object-pool"}
# Independent minimum coverage. A producer may disappear from the catalogue
# only after the corresponding dependency has been reconsidered here too.
REQUIRED = {
    "listener-offer": {"turn", "listener-refresh"},
    "listener-refresh": {"lease-pickup", "pool-publication"},
    "observer": {"drain", "termination"},
    "drain": {"turn", "retry", "observer", "handoff", "pool-retirement", "connection-check", "session-snapshot"},
    "session-snapshot": set(),
    "connection-check": {"pool-publication", "pool-room", "pool-callback", "lease-pickup", "session-snapshot"},
    "turn": {"observer", "pool-callback", "lease-pickup", "rate-turn", "pool-room", "connection-check"},
    "rate-turn": {"pool-callback", "rate-reentry"},
    "rate-reentry": set(),
    "pool-room": {"retained-lease", "lease-pickup", "pool-callback"},
    "retained-lease": {"rate-turn", "pool-callback", "observer"},
    "retry": {"timer", "turn", "handoff"},
    "timer": set(),
    "handoff": {"turn"},
    "termination": {"turn", "observer"},
    "batch-drain": {"batch-handoff", "batch-cleanup-launch", "pool-retirement"},
    "pool-retirement": {"pool-callback", "pool-publication", "lease-pickup"},
    "pool-publication": {"pool-callback"},
    "lease-pickup": {"pool-callback"},
    "pool-callback": set(),
    "batch-handoff": set(),
    "batch-cleanup-launch": set(),
    "progress-dispatch": set(),
    "daemon-admission": {"daemon-registry", "rate-turn", "pool-room", "connection-check", "daemon-shutdown"},
    "daemon-registry": {"drain", "termination"},
    "daemon-shutdown": {"daemon-admission", "daemon-registry"},
}
# Minimum operations for each wait, grouped by the Java class that makes the decision.
# Extra links are welcome. A second use of a method cannot cover a missing first one.
# Probe and listener steps tied to particular schedules are checked with those schedules.
LIFECYCLE_ANCHORS = {
    # Closing from a callback, returning borrowed work and stopping the owned executor
    # are separate decisions, even when they all involve the same worker.
    "observer": {
        "MailerImpl": "close checkBlockingClose",
        "MailSendOperations": ("isCurrentOperation currentOwners beginBorrowerClose contains "
                               "needsBorrowedWorker updateRetryDemand"),
        "MailSendExecutor": "isCurrentWorker beginCloseWait",
        "WorkerCloseWaits": "reserve wouldWaitForCaller wouldTakeLastWorker findBlocked close",
        "MailSendRetryingSubmission": "forEachDelegate",
        "RoutedConnectionScope": "forEachDelegate",
        "MailSendOperation": "releaseRetryTicket retiredBeforeExecution publishOutcomeAndComplete",
        "MailSendAttempt": "complete finishReporting",
        "MailSendObserverNotifier": "notifyCompletion",
        "MailSendReportingWarnings": "observerFailure",
        "MailSendTelemetryRecorder": "complete",
    },
    "drain": {
        "MailerImpl": ("closeAsync drainExecutorAndCloseConnectionPools closeOwnedFailoverMailer selectedOwnerOrNull "
                       "withOpenConnection withConnectionCheck"),
        "MailConnectionRoute": "recordDefinitiveSkips visitSelectedCandidate withCurrentMember",
        "DestinationConnectionObserver": "operations",
        "MailSendOperations": ("enter shutdown releaseBorrowedWorker finished claimCleanup tryOpenScope withinOperation "
                               "openScope begin completeUnstarted startReporter awaitShutdown"),
        "MailSendOperation": "finish reportUnstarted withinParticipants",
        "RoutedConnectionScope": "closeDelegatedScopes",
    },
    "termination": {
        "MailerImpl": "drainExecutorAndCloseConnectionPools",
        "MailSendExecutor": "isCurrentWorker shutdown",
    },
    "session-snapshot": {
        "PinnedConnection": "detach configureHooks rememberInstallation verifyDeployment",
        "ConnectionConfigurationResolver": "pinningSources describePinSource",
        "BatchSupport": "prepareRegistration",
        "BatchTransportEngine": "rejectDeclaredProviderOwnedPool",
        "ValidatedConnectionPlan": "create verifyClaimedBaseline",
        "LockedSmtpConfiguration": "finishOwnedTlsSetup",
        "LockedSmtpConnectionRequirements": "verifyEngineOwnership",
        "MailTransportLifecycleResolver": "configureServerPublicKeyPinning configuredProviderClass selectedProvider canUseTlsEngine",
        "SessionConfigurationChanges": "capture apply restore",
        "SessionBasedEmailToMimeMessageConverter": "removeSendingContext",
        "MailerImpl": ("construct constructNode activatePools preparePoolRegistration standalone rollback retireConstructionResources "
                       "claimSessionOwnership closeAsync checkBlockingClose launchShutdown startShutdownThread "
                       "closeOwnedConnectionResources releaseSessionOwnership removeSessionOwner failedOwnerRelease "
                       "intendedEnvelope"),
        "MailSendOperations": "admissionMonitor sealAdmission whileReadingSessionSettings",
        "MailSendAdmission": "sealForShutdown",
        "RehearsalSessionContext": ("copyPreparationSettings captureProperties freezeForShutdown "
                                    "wouldBlockRetirement awaitLiveCopies"),
        "SessionPropertyObservation": "snapshot",
    },

    # Giving back a worker enables the alarm. Signalling its dispatcher and winning
    # another handoff each have their own point of failure.
    "turn": {
        "MailerImpl": "sendMailAsynchronously sendSimpleBatchAsynchronously",
        "MailSendOperations": "beginAsyncEmail beginAsync schedule",
        "MailSendAdmission": "admitTask",
        "MailSendExecutor": "execute finishTurn",
        "MailSendOperation": "runTurn",
    },
    "timer": {
        "MailSendExecutor": "finishTurn",
        "MailSendRetryCoordinator": "activate signalReady awaitReadyTicket dispatch",
    },
    "handoff": {
        "MailSendOperations": "schedule",
        "MailSendAdmission": "admitTask leftExecutor",
        "MailSendExecutor": "submitAdmitted handOffDuringWorkerTurnover start claimExit retireStrandedTasks",
        "MailSendOperation": "resume readOperation rejectTurn finishRejectedAdmission releaseRetryTicket",
    },
    "retry": {
        "MailSendReplaySnapshot": "capture",
        "MailTransportAdapterResolver": "prepareForRepeatedSubmission",
        "MailSendOperations": "retainCurrentScope updateRetryDemand",
        "MailSendOperation": "parkRetry resume releaseRetryTicket closeRetryingWork",
        "RoutedConnectionScope": "retainParticipatingMailerScopes closeAttemptResources closeConnection",
        "ReadyMailSend": "sendAndClose releaseAttempt",
        "MailSendRetryingSubmission": "logRetry recordProviderInvocation invokeAndReleaseAttempt close",
        "MailSendAttempt": "submissionInvoked submissionReturned submissionFailed",
    },
    "progress-dispatch": {
        "MailSendProgressRecorder": "publishUpdate",
        "MailSendProgressDispatcher": ("startDispatcherIfNeeded dispatchPending awaitNextNotification "
                                       "handOff deliver acknowledge"),
        "MailSendReportingWarnings": "observerFailure",
    },

    # Accepted batch work survives a failed cleanup launch. A worker that does
    # start must drain both tasks and registrations before retiring its pools.
    "batch-handoff": {
        "BatchTransportExecutor": "submitAccepted enterExecution rejectUnstarted finish",
    },
    "batch-cleanup-launch": {
        "BatchTransportExecutor": "cleanupLauncher close startCleanup launchCleanupWorker detachedView",
    },
    "batch-drain": {
        "BatchTransportExecutor": ("registerSession beginShutdown cancelAcceptedWork awaitAcceptedWork "
                                   "closeOwnedResources completeShutdown completeShutdownFuture"),
        "BatchTransportEngine": "prepareRegistration registerPrepared shutdown",
    },
    "pool-publication": {
        "BatchSupport": "registerMember",
        "BatchTransportExecutor": "registerSession requireIndependentClusterAccess configurationFor",
        "BatchTransportEngine": ("requireIndependentChange tryRegister registerPrepared registerPool addMember "
                                 "publishMember rollbackEmptyCluster validateClaim"),
        "PoolSettings": "newPoolWorker",
    },
    "pool-retirement": {
        "MailerImpl": "drainExecutorAndCloseConnectionPools",
        "BatchTransportExecutor": "closeOwnedResources",
        "BatchTransportEngine": "shutdown shutdownPool forgetRetiredClusters",
        "PoolSettings": "newPoolWorker expirationPolicy",
    },
    "pool-callback": {
        "PinnedConnection": "allowsBackgroundSetup verify",
        "DestinationConnectionObserver": "isBackgroundConnectionAllowed",
        "MailerImpl": "close backgroundConnectionPermission",
        "PoolCallbackScope": "enter protect isActive close",
        "BatchTransportExecutor": "close",
        "BatchTransportEngine": "claimRegistered release invalidate",
        "PoolSettings": "toSmtpClusterConfig newPoolWorker",
        "LifecycleDelegatingTransportImpl": "signalTransportUsed signalTransportFailed",
        "RoutedMailConnection": "registerEmailAbort",
        "AcquiredMailTransport": "registerEmailAbort",
        "MailTransportLifecycleResolver": "registerAbort",
        "OAuth2AccessTokenResolver": "resolveProvidedToken",
    },

    # A borrower can give up its rate turn while keeping precedence. Room,
    # allowance and a live lease each have a different owner.
    "rate-turn": {
        "EmailSendingAllowance": "reserve",
        "ReadyMailSend": "reserveAllowance reacquire",
        "PoolAllowanceHandoff": "regainAllowance",
        "MailSendRateLimiter": ("reserve awaitReservation waitForEarlierRequest yieldForPool resumeAfterPool "
                                "commit chargeAndRelease release"),
    },
    "rate-reentry": {
        "MailSendRateLimiter": "waitForEarlierRequest wakeWaiters",
        "PoolAllowanceHandoff": "precedenceNanos tryRejoin rateGranted reportGrantIfReceived reportRateWait",
        "PoolBorrowingBudget": "pauseForRate rateGranted remainingNanos",
        "BatchSupport": "hasCapacity shutdownConnectionPools",
        "BatchTransportEngine": "borrowingLimitNanos awaitCapacity",
        "MailSendDiagnosticsRecorder": "samplePoolTransition startRateLimitWaitAt resumeConnectionAcquisitionAt",
    },
    "pool-room": {
        "ReadyMailSend": "borrow",
        "PoolAllowanceHandoff": "borrow",
        "BatchSupport": "startBorrowing awaitCapacity",
        "PoolBorrowingBudget": "claimNanos",
        "BatchTransportEngine": ("validateClaim checkBorrowingTime awaitCapacity claimRegistered "
                                 "tryClaimSelected trackLease"),
        "AcquiredMailTransport": "tryAcquirePooled",
        "MailSendDiagnosticsRecorder": "beginConnectionStep acquisitionElapsedNanos finishConnectionStep startCleanup",
    },
    "retained-lease": {
        "MailConnectionRoute": "selectMember execute checkRetainedGroup checkProposedRoute tryConnectionAttempts",
        "RoutedConnectionScope": "tryReplacement closeAfterFailure",
        "RoutedMailConnection": "sendWithSendingAllowance",
        "ConnectionRecovery": "inspectForRetainedRoute requireBypassPermission close",
        "ConnectionSetupFailure": "blockingFailure",
        "PoolCapacity": "forRetainedRoute hadEligibleMember requireBypassPermission",
        "FailoverSharedSends": "reconsiderEarlierDestinations",
        "BatchSupport": "trySelectAvailableTransport",
        "BatchTransportEngine": "trySelect",
    },
    "lease-pickup": {
        "AcquiredMailTransport": ("acquireDirect acquirePooled observePhysicalSetup rememberInterruption connected "
                                  "returnUnhandedLease registerEmailAbort recordLeaseFailure "
                                  "requireUsableForNextEmail finish"),
        "LifecycleDelegatingTransportImpl": ("pickup returnBeforePickup registerEmailAbort "
                                            "invalidateAndAwaitDisposal awaitInvalidatedDisposal"),
        "BatchTransportEngine": "release invalidate",
        "MailSendControl": "onStop fire close",
        "MailTransportLifecycleResolver": ("configure requireAbortSupport findAbortAction runAbort "
                                           "observeConnectionSetup closeProgressRegistration"),
        "TransportConnectionHelper": "registerAbort connectTransport",
        "OAuth2AccessTokenResolver": "resolveProvidedToken",
        "MailSendDiagnosticsRecorder": "connectionAcquired",
        "ConnectionSetupFailure": "classify collectCauses hasUnresolvedCleanup",
        "ConnectionRecovery": "claimPublication checkContinuation",
        "MailTransportAdapterResolver": "consult sendUsingAdapter sendUsingGenericTransport",
        "TransportRunner": "invokeCustomSubmission invokePreparedSubmission sendMessageOnTransport",
        "SendMailsInSimpleBatchClosure": "registerAbortOrClose sendEmailsUsingSingleTransport",
        "SendMailsWithOpenConnectionClosure": "openSmtpTransport sendOnOpenConnection closeTransportIfOpened",
        "RetainedMailSendRetry": "send",
        "RoutedMailConnection": "send close",
    },

    "listener-offer": {
        "CapacityDispatcher": "register requestInspection inspectNext inspectAdmission subscribeToPool offerNext remove",
        "CapacityRegistrationImpl": "nextOffer canUsePublishedRoom applyResult settle closeIfRunningOnSendWorker",
        "CapacityInvocation": "entryRefusal canPark handOff",
        "CapacityHandler": "capacityChanged",
        "MailSendAdmission": "placesForOffers",
    },
    "listener-refresh": {
        "CapacityDispatcher": "poolCapacityChanged nextPoolCheck finish",
        "CapacityRegistrationImpl": "poolHasRoom",
        "PoolCapacityWatch": ("refreshAndCheckCapacity inspectRoute followMembers subscribeToRoute publish "
                              "hasPublishedRoom invalidateBusyRoute scheduleRecheck deliverRecheck close"),
        "PoolCapacity": "inspectCluster captureBusyMembers stillEligible",
        "BatchSupport": "selectTransport hasCapacity",
        "ConnectionRecovery": "signalCapacityChange",
    },
    "connection-check": {
        # Capture and admission, including checks before and after a pooled claim.
        "MailerImpl": "ensureConnectionTestAllowed scheduleConnectionCheck deliveryMetadata intendedEnvelope",
        "MailSendOperations": "whileReadingSessionSettings rejectNestedConnectionCheck tryOpenScope",
        "PoolCallbackScope": "isActive",
        "PoolLeaseScope": "isActive acquired returned",
        "BatchTransportEngine": "claimRegistered tryClaimSelected execute",
        "AcquiredMailTransport": "acquirePooled returnUnhandedLease close",
        "FailoverSharedSends": "invokePinnedCallback",
        "BatchSupport": "poolMembers",
        "DestinationConnectionObserver": "operations",
        "DeliveryRoute": "capture captureRoutes captureCluster snapshot visit probe preview",
        "MailerHelper": "validateAddress",
        "SessionPropertyReader": "read",
        "SessionPropertyObservation": "snapshot",
        "RehearsalSessionContext": "captureProperties",
        "SessionBasedEmailToMimeMessageConverter": "context verifySelectedSession",
        "LockedSmtpConfiguration": "verifySelected",
        "LockedSmtpConnectionRequirements": "verifySession",
        "MailerSessionSettings": "transportStrategy",
        # Provider entry, replies and cleanup may each observe an interruption.
        "SmtpProbeReports": "begin configuredHost configuredPort setting",
        "SmtpProbeRequest": "checkEmail observe wasObserved record close",
        "SmtpConnectionProbe": "prepareConnector verifySetup getPasswordAuthentication reportInterruption finishConnection setupReport interrupted",
        "OAuth2AccessTokenResolver": "resolveProvidedToken",
        "TransportRunner": "runOnSessionTransport",
        "AngusSmtpConnectionProbeAdapter": "isolateSocketFactories isolateTlsFactory createTransport supportsProvider",
        "AngusProbeTransport": ("isPipeliningCompatible connectForProbe protocolConnect startTLS readServerResponse observeInterruption "
                                "closeTransport releaseConnectionResources recordFailure recordCleanupFailure "
                                "recordDisposalFailure reportCleanup close"),
        "AngusProbeTlsObserver": "captureDetails peerIdentities verify optionalFingerprint keyMismatch",
        "AngusVerifierSupport": "verifiesPeer",
        "PinnedConnection": "verifyTlsSettings hooksIntact",
        "ProbeSessionSettings": "verify captureSettings verifyDestination replacing requireSameSetting reportEndpoint",
        "ServerPublicKeyPins": "fingerprint",
        "AngusServerPublicKeyVerifier": "peer fingerprint check",
        "AngusMailTransportLifecycleAdapter": "configureServerPublicKeyPinning verifyPinningRoute canUseEngine usesStandardSmtpTransport",
        "ManagedAngusTransport": "isPipeliningCompatible supportsPipelining",
        "AngusMailTransportAdapter": "verifyRequireTlsConnection",
        "AngusRecipientProbe": "check checkEnvelope",
        "ProbeEnvelopeCommands": "resolveSender verifyCapabilities",
        "ProbeInterruption": ("attach observe read readKey readOptionalKey replace verifySetup readWhileActive requireActiveSetup stoppedSetup closeSocket "
                              "reportSocketStatusFailure reportSocketCloseFailure resetSocketFailures close"),
        # Factories can transfer or dispose of the underlying socket during setup.
        "AngusWriteTimeoutScheduler": "isolateProbe",
        "AngusSocketFactory": ("rebind forProbe find matchesConfiguredProxy resolveSocksPort createSocket "
                               "selectedLegacyFactory legacyFactory createUnconnectedSocket socksSocket "
                               "createDirectPhysicalSocket createDefaultPhysicalSocket "
                               "verifyPhysicalSocket disposeFailedSocket"),
        "AngusSocketFactories": "requireCompatibleFallback requireTlsSockets resolveFactory resolveLegacyFactory invokeFactory loadFactoryClass",
        "AngusSslSocketFactory": ("forProbe create activeDelegate delegate checkSelectedFactory "
                                  "isServerTrusted closeFailedSocket"),
        "AuthenticatedSocksSocketProvider": ("wrap observe requireActiveSetup reportSocketStatusFailure "
                                             "reportSocketCloseFailure"),
        "SocksSocket": ("providerFor connect establishTunnel connectToProxy negotiateTunnel publishDestination "
                        "requireActiveSetup observeInterruption observe prepareReplyRead withinBudget writeRequest "
                        "closeAfterFailure closePhysical close"),
        "SocksAuthenticationHelper": "shouldAuthenticate performUserPasswordAuthentication",
        "SocksCommandSender": "send checkServerReply",
    },

    # Reply ownership, the lifetime of a cached Mailer and shutdown of the
    # daemon can end independently.
    "daemon-admission": {
        "DaemonServer": ("serveConnection transferExecutionRequest admitApplicationRequest completeApplicationRequest "
                         "awaitApplicationResult refuseIfUnadmitted releaseOwnership boundedExecutor"),
        "DaemonProtocol": "readRequest validateFreshness",
        "RequestLedger": ("register registrationForDuplicate retainCompletedResult encodedLength "
                          "discardOutputsUntilWithinLimit removeOldestTerminal pruneExpiredEntries completeIncomplete "
                          "completedBefore"),
        "CliCommandLineConsumerResultHandler": "runProbe printProbe",
    },
    "daemon-registry": {
        "DaemonStartupConfiguration": "copySystemProperties captureDeclarations encodeResolvedValue",
        "DaemonMailerRegistry": ("registerEntry constructMailerIfNeeded publish awaitMailerConstruction "
                                 "tryAcquireExisting acquireReady release reserveCapacityOrRetireOldest retireOldestIdle "
                                 "idleAge canRetire retireIfExpired retireExpiredEntries retire removeRetired forceRetire "
                                 "freezeForShutdown awaitActiveLeasesUntil hasActiveLeasesBefore startShutdownClose "
                                 "closeWhenConstructed closeWithin closeAfterExecutorDrainAsync observeInterruptedClose "
                                 "completeClose"),
    },
    "daemon-shutdown": {
        "DaemonBootstrap": "executeManagementCommand",
        "DaemonServer": ("requestStop stopResult cleanup drainApplicationRequests retireMailerRegistry drainNetworkWorkers "
                         "awaitOwnedWorkAndCleanup hasPendingCleanup closeInstanceLock"),
        "DaemonIoDeadline": "after",
        "DaemonShutdown": ("beginAuthenticatedStop enterJvmShutdown applicationRemainingNanos remainingNanos "
                           "awaitJvmShutdown awaitDeadlineAndTerminate"),
        "DaemonStateStore": "tryLock close",
    },
}
JAVA_BOUNDARIES = {
    "drain": {"MailerSessionOwnershipTest", "MailerShutdownContractTest", "ReporterStartupTest"},
    "handoff": {"MailSendInitialHandoffTest", "MailSendReportFirstTest", "MailSendStartupHandoffTest",
                "MailSendPeerStartupTest", "MailSendRetryHandoffTest", "PickupControlContractTest",
                "MailSendAdmissionTest", "MailSendExecutorTest", "BufferedWorkerStartupTest"},
    "daemon-admission": {"DaemonAdmissionReplayTest", "DaemonExecutionAdmissionTest", "RequestLedgerTest",
                         "DaemonControlSaturationProcessTest", "DaemonShutdownRelayTest"},
    "daemon-registry": {"CliTlsConfigurationTest", "DaemonStartupConfigurationProcessTest", "DaemonProcessLauncherTest", "CliSelectedMailerProfileTest",
                        "DaemonMailerRegistryReplayTest", "DaemonMailerRegistryTest", "DaemonExistingMailerLeaseTest",
                        "DaemonMailerRegistryEvictionTest", "DaemonMailerRegistryShutdownTest"},
    "daemon-shutdown": {"DaemonShutdownReplayTest", "DaemonShutdownTest", "DaemonBoundedShutdownProcessTest",
                        "DaemonControlSaturationProcessTest", "DaemonShutdownNetworkTest", "DaemonShutdownRelayTest"},
    "connection-check": {"PinRouteTest", "SmtpPublicKeyPinningTest",
                         "ServerPublicKeyPinConfigurationTest", "DeliveryRouteInspectionTest", "SmtpConnectionProbeTest", "MailerConnectionTestLifecycleTest",
                         "ProbeSessionTest", "ProbeSettingsTest", "ProbeSettingsDecorationTest", "ProbeCaptureReplayTest",
                         "ProbeProxyInterruptionTest", "ProbeReplyBoundaryTest", "SocksSocketProviderTest",
                         "ProbeAuthenticationReplyTest", "ProbeCleanupReplyTest",
                         "PooledDiagnosticTest", "PooledDiagnosticReplayTest",
                         "RetryEntryScopeTest", "ProbeInterruptionContractTest", "MailerPickupContractTest",
                         "ProbeFactoryInterruptionTest", "SmtpSocketFactoryFallbackCharacterizationTest",
                         "ProbeSocketHandoffTest", "AngusProbeTlsObserverTest", "AngusSslSocketFactoryTest", "ExecutionScenarioTest"},
    "session-snapshot": {"SessionConstructionContractTest", "MailerLifecycleTest", "MailerImplTest", "ReusedSessionOAuth2ProviderTest",
                         "NamedMailerConfigTest", "SessionApplicationContractTest", "ServerPublicKeyPinConfigurationTest", "ServerKeyRotationTest",
                         "MailerShutdownContractTest", "ProbeSettingsTest",
                "MailerSessionOwnershipTest", "BorrowedExecutorCloseTest"},
    "listener-offer": {"MixedListenerProgressTest", "MixedListenerReplayTest", "PublishedPoolRoomTest",
                       "ListenerContinuityTest", "ListenerProgressTest", "DispatchAdmissionJoinTest", "CapacityDispatchTest",
                       "DispatchProgressTest", "CapacityListenerModelTest"},
    "listener-refresh": {"MixedListenerReplayTest", "PublishedPoolRoomTest",
                         "ListenerContinuityTest", "ListenerProgressTest", "WatchLifetimeTest", "SelectorRecoveryJoinTest",
                         "PoolCapacityWatchTest", "PoolRecheckTest"},
    "rate-turn": {"PoolAllowanceProgressTest", "MailSendRateLimiterTest", "RatePoolJoinTest",
                "MailerSendingLimitsTest"},
    "rate-reentry": {"PoolTimeTest", "RatePoolJoinTest", "BatchTransportSelectionTest", "PooledRateOrderTest",
                     "PoolWaitDeadlineTest", "PoolRateTimingTest", "MailSendTelemetryDiagnosticsTest"},
    "pool-room": {"PoolAllowanceProgressTest", "BatchTransportSelectionTest", "PoolTimeTest", "ZeroWaitPoolContractTest",
                  "ClaimObservationOwnershipTest", "PoolWaitDeadlineTest"},
    "retained-lease": {"RetainedPoolProgressTest", "RetainedPoolJoinTest", "BatchSwitchTest", "PoolCapacityWatchTest", "RetiredRouteMembershipTest", "RetainedRoutePolicyTest",
                "BatchRetryJoinTest", "RetainedScopeTest"},
    "pool-publication": {"BatchTransportExecutorShutdownTest", "PoolCallbackCloseTest",
                "PoolRegistryReentryTest", "BatchSupportTest"},
    "lease-pickup": {"CheckedLifecycleAdapterTest", "MailTransportLifecycleResolverTest",
                     "CheckedProviderExitTest", "CheckedProviderSetupTest", "AcquiredConnectionObservationTest", "LifecycleDelegatingTransportImplTest", "PinnedConnectionAbortTest",
                     "FailoverProviderContractTest", "RetryProviderBoundaryContractTest", "MailTransportAdapterResolverTest",
                "MailSendControlTest",
                "LeaseHealthTest", "ReportingFailureTest", "ConnectionFailoverTest", "ConnectionSetupAuthenticationFailureTest", "ConnectionRecoveryOwnershipTest"},
    "pool-retirement": {"BatchTransportExecutorShutdownTest", "PoolCallbackCloseTest", "PoolIdleExpiryTest"},
    "pool-callback": {"CoreDemandTest", "ServerKeyRotationTest",
                      "ServerPublicKeyPinConfigurationTest", "PoolCallbackCloseTest", "SimpleBatchTransportSetupCleanupTest", "BatchTransportExecutorShutdownTest",
                      "OAuth2AccessTokenProviderTest"},
    "batch-drain": {"BatchTransportExecutorShutdownTest"},
    "batch-handoff": {"BatchTransportExecutorShutdownTest", "BatchPickupContractTest"},
    "batch-cleanup-launch": {"BatchTransportExecutorShutdownTest", "BatchShutdownContractTest"},
    "progress-dispatch": {"MailSendProgressDispatcherTest", "MailSendProgressSmtpTest",
                "ReportingFailureTest"},
    "observer": {"BorrowedExecutorCloseTest",
                "ReportingFailureTest"},
    "retry": {"CheckedLifecycleAdapterTest",
                     "CheckedProviderExitTest", "BorrowedExecutorCloseTest",
                "MailSendCleanupControlTest", "CheckedProviderTelemetryTest", "ReportingFailureTest"},
    "timer": {"MailSendAdmissionTest",
                "MailSendRetrySchedulingTest"},
}
TEST_MODULES = {
    "CliTlsConfigurationTest": "cli-module",
    "NamedMailerConfigTest": "simple-java-mail",
    "MailSendRetrySchedulingTest": "simple-java-mail",
    "CheckedProviderExitTest": "simple-java-mail",
    "CheckedLifecycleAdapterTest": "simple-java-mail",
    "MailTransportLifecycleResolverTest": "core-module",
    "CheckedProviderSetupTest": "simple-java-mail",
    "CheckedProviderTelemetryTest": "simple-java-mail",
    "LeaseHealthTest": "simple-java-mail",
    "MailSendCleanupControlTest": "simple-java-mail",
    "ReportingFailureTest": "simple-java-mail",
    "ConnectionFailoverTest": "simple-java-mail",
    "ConnectionSetupAuthenticationFailureTest": "simple-java-mail",
    "ConnectionRecoveryOwnershipTest": "simple-java-mail",
    "BatchRetryJoinTest": "simple-java-mail",
    "RetainedScopeTest": "simple-java-mail",
    "MailerSendingLimitsTest": "simple-java-mail",
    "BorrowedExecutorCloseTest": "simple-java-mail",
    "MailerSessionOwnershipTest": "simple-java-mail",
    "MailSendAdmissionTest": "simple-java-mail",
    "MailSendExecutorTest": "simple-java-mail",
    "BufferedWorkerStartupTest": "simple-java-mail",
    "PoolRegistryReentryTest": "batch-module",
    "BatchSupportTest": "batch-module",
    "MailSendControlTest": "core-module",
    "ProbeProxyInterruptionTest": "simple-java-mail",
    "ProbeReplyBoundaryTest": "simple-java-mail",
    "ProbeAuthenticationReplyTest": "simple-java-mail",
    "ProbeCleanupReplyTest": "simple-java-mail",
    "SocksSocketProviderTest": "authenticated-socks-module",
    "ProbeFactoryInterruptionTest": "simple-java-mail",
    "SmtpSocketFactoryFallbackCharacterizationTest": "simple-java-mail",
    "ProbeSocketHandoffTest": "angus-mail-provider-module",
    "AngusProbeTlsObserverTest": "angus-mail-provider-module",
    "AngusSslSocketFactoryTest": "angus-mail-provider-module",
    "ExecutionScenarioTest": "simple-java-mail",
    "ProbeSessionTest": "simple-java-mail",
    "ProbeSettingsTest": "simple-java-mail",
    "ProbeSettingsDecorationTest": "simple-java-mail",
    "ProbeCaptureReplayTest": "simple-java-mail",
    "PooledDiagnosticTest": "simple-java-mail",
    "PooledDiagnosticReplayTest": "simple-java-mail",
    "BatchShutdownContractTest": "batch-module",
    "BatchPickupContractTest": "batch-module",
    "MailerShutdownContractTest": "simple-java-mail",
    "ReporterStartupTest": "simple-java-mail",
    "MailerPickupContractTest": "simple-java-mail",
    "PickupControlContractTest": "simple-java-mail",
    "ProbeInterruptionContractTest": "simple-java-mail",
    **dict.fromkeys(DAEMON_SUITES, "cli-module"),
    "MailSendRetryHandoffTest": "simple-java-mail",
    "MailSendInitialHandoffTest": "simple-java-mail",
    "MailSendStartupHandoffTest": "simple-java-mail",
    "MailSendPeerStartupTest": "simple-java-mail",
    "MailSendReportFirstTest": "simple-java-mail",
    "PoolIdleExpiryTest": "batch-module",
    "DeliveryRouteInspectionTest": "simple-java-mail",
    "SmtpConnectionProbeTest": "simple-java-mail",
    "ServerPublicKeyPinConfigurationTest": "simple-java-mail",
    "ServerKeyRotationTest": "simple-java-mail",
    "PinRouteTest": "simple-java-mail",
    "CoreDemandTest": "simple-java-mail",
    "SessionConstructionContractTest": "simple-java-mail",
    "MailerLifecycleTest": "simple-java-mail",
    "MailerImplTest": "simple-java-mail",
    "ReusedSessionOAuth2ProviderTest": "simple-java-mail",
    "SessionApplicationContractTest": "simple-java-mail",
    "SmtpPublicKeyPinningTest": "simple-java-mail",
    "MailerConnectionTestLifecycleTest": "simple-java-mail",
    "RetryEntryScopeTest": "simple-java-mail",
    "MixedListenerProgressTest": "simple-java-mail",
    "MixedListenerReplayTest": "simple-java-mail",
    "PublishedPoolRoomTest": "simple-java-mail",
    "ListenerProgressTest": "simple-java-mail",
    "ListenerContinuityTest": "simple-java-mail",
    "DispatchAdmissionJoinTest": "simple-java-mail",
    "CapacityDispatchTest": "simple-java-mail",
    "DispatchProgressTest": "simple-java-mail",
    "CapacityListenerModelTest": "simple-java-mail",
    "WatchLifetimeTest": "simple-java-mail",
    "SelectorRecoveryJoinTest": "simple-java-mail",
    "PoolRecheckTest": "simple-java-mail",
    "ZeroWaitPoolContractTest": "simple-java-mail",
    "ClaimObservationOwnershipTest": "batch-module",
    "PoolAllowanceProgressTest": "simple-java-mail",
    "RetainedPoolProgressTest": "simple-java-mail",
    "BatchTransportSelectionTest": "batch-module",
    "MailSendRateLimiterTest": "simple-java-mail",
    "RatePoolJoinTest": "simple-java-mail",
    "PoolTimeTest": "simple-java-mail",
    "PoolRateTimingTest": "simple-java-mail",
    "MailSendTelemetryDiagnosticsTest": "simple-java-mail",
    "RetainedPoolJoinTest": "simple-java-mail",
    "BatchSwitchTest": "simple-java-mail",
    "PoolCapacityWatchTest": "simple-java-mail",
    "PooledRateOrderTest": "simple-java-mail",
    "PoolWaitDeadlineTest": "simple-java-mail",
    "RetainedRoutePolicyTest": "simple-java-mail",
    "RetiredRouteMembershipTest": "simple-java-mail",
    "LifecycleDelegatingTransportImplTest": "batch-module",
    "PinnedConnectionAbortTest": "simple-java-mail",
    "FailoverProviderContractTest": "simple-java-mail",
    "RetryProviderBoundaryContractTest": "simple-java-mail",
    "MailTransportAdapterResolverTest": "simple-java-mail",
    "AcquiredConnectionObservationTest": "simple-java-mail",
    "OAuth2AccessTokenProviderTest": "simple-java-mail",
    "PoolCallbackCloseTest": "simple-java-mail",
    "SimpleBatchTransportSetupCleanupTest": "simple-java-mail",
    "BatchTransportExecutorShutdownTest": "batch-module",
    "MailSendProgressDispatcherTest": "simple-java-mail",
    "MailSendProgressSmtpTest": "simple-java-mail",
}


def read():
    return parse_json((HERE / "wait-contracts.json").read_text(encoding="utf-8"))


def verify_handoffs(waits, registry):
    """Keep distinct Java waits visible even when the owner and the expected answer are identical."""
    require(LIFECYCLE_ANCHORS.keys() == waits.keys(), f"Review wait operations {LIFECYCLE_ANCHORS.keys() ^ waits.keys()}")
    # One schedule can exercise several waits. Check the link at each wait before taking the union.
    shared = {
        "observer": {"close-self", "close-independent", "close-borrowed-async", "close-retry-async", "close-borrowed",
                     "close-borrower", "close-idle", "close-shared-same", "close-shared-siblings", "close-shared-draining"},
        "drain": {"close-independent", "close-accepted", "close-retry-async"},
        "turn": {"close-independent", "close-borrowed-async", "close-retry-async"},
        "termination": {"close-owner", "close-owner-async", "close-idle"},
        "timer": {"close-retry-timer", "close-retry-due"},
        "handoff": {"close-borrowed", "close-retry-due", "close-retry-async"},
        "retry": {"close-retry-async", "close-accepted", "close-retry-timer", "close-retry-due"},
    }
    for name, expected in shared.items():
        found = waits[name].get("evidence", [])
        require(len(found) == len(expected) and set(found) == expected,
                f"{name}: expected {sorted(expected)}, found {found}")
    drivers = {
        "connection-check": {"probe", "probe-startup", "pooled-diagnostic", "probe-capture", "pin-route"},
        "pool-callback": {"core-demand"},
        "listener-offer": {"publication"},
    }
    for name, owners in drivers.items():
        expected = {key for key, case in registry.items() if case.profile.driver in owners}
        found = Counter(waits[name].get("evidence", []))
        require(expected and found == Counter(expected),
                f"{name}: missing {sorted(expected - found.keys())}, misplaced {sorted(found.keys() - expected)}, "
                f"duplicate {sorted(key for key, count in found.items() if count > 1)}")
    for name, wait in waits.items():
        sources = set(wait["sources"])
        for owner, methods in LIFECYCLE_ANCHORS[name].items():
            for method in methods.split():
                anchor = f"{owner}.{method}"
                require(anchor in sources, f"{name}: missing {anchor}")
        evidence = wait.get("evidence", [])
        require(len(evidence) == len(set(evidence)), f"{name}: duplicate evidence")
        if name not in shared and name not in drivers and not name.startswith("daemon-"):
            require(not evidence, f"{name}: unexpected replay evidence {evidence}")
    verify_pin_waits(registry)
    verify_probe_waits(waits["connection-check"], registry)
    verify_listener_waits(waits["listener-offer"], registry)


def verify_daemon_waits(waits, registry):
    # Each driver owns exactly one wait. A globally complete set could still
    # hide a missing ledger check under shutdown, or a duplicate under a library wait.
    daemon = catalogs(registry)["cli-module"]
    for name in ("daemon-admission", "daemon-registry", "daemon-shutdown"):
        wait = waits[name]
        expected = {key for key, case in daemon.items() if case.profile.driver == name}
        found = wait.get("evidence", [])
        require(expected and len(found) == len(expected) and set(found) == expected,
                f"{name}: missing, duplicate or misplaced evidence {sorted(expected ^ set(found))}")
        for key in expected:
            require(daemon[key].profile.suite in JAVA_BOUNDARIES[name], f"{name}: wrong Java suite for {key}")
    return daemon.keys()


def actions(case):
    return [action for action, _ in case.steps if not action.startswith("UNCHANGED")]


def verify_pin_waits(registry):
    # Check the observable effect and the operation that produced it. Both calls used to report "inside".
    for name, token, start in (
            ("core-demand-close", "first", [("Check", "CapacityState")]),
            ("core-demand-final", "last", [("Check", None), ("Answer(TRUE)", None), ("Reserve", None),
                                           ("Recheck", "CapacityState")])):
        case = registry.get(name)
        require(case and case.model == "CoreDemand" and case.profile.suite == "CoreDemandTest"
                and case.profile.driver == "core-demand" and case.profile.actors == ("worker", "owner")
                and case.inputs == token + " close return reuse" and case.checkpoints == ["callback", "session", "session"]
                and case.steps == start + [("Close", "ReleaseState"), ("Answer(FALSE)", None),
                                           (r"(Reserve \/ Commit)", None), ("Drain", "ReleaseState")],
                f"review {name} and the permission it exercises")

    for name, inputs in (("pin-route-strict", "strict key dispose route"),
                         ("pin-route-permitted", "permitted key dispose route"),
                         ("pin-route-outage", "strict outage dispose route"),
                         ("pin-route-outage-permitted", "permitted outage dispose route"),
                         ("pin-route-unknown", "strict unknown dispose route"),
                         ("pin-route-unknown-permitted", "permitted unknown dispose route"),
                         ("pin-route-incompatible", "incompatible")):
        case = registry.get(name)
        steps = [("Build(TRUE, FALSE)", "phase")]
        checkpoints = ["build"]
        if inputs != "incompatible":
            policy, verdict = inputs.split()[:2]
            permit = "TRUE" if policy == "permitted" else "FALSE"
            steps = [(f"Build(FALSE, {permit})", "phase"), (f'Observe("{verdict}")', None),
                     ("Dispose", "DisposalState"), ("Decide", "visit")]
            checkpoints += ["disposal", "visit"]
        require(case and case.model == "PinRoute" and case.profile.suite == "PinRouteTest"
                and case.profile.driver == "pin-route" and case.profile.actors == ("sender", "A", "B")
                and case.inputs == inputs and case.steps == steps and case.checkpoints == checkpoints,
                f"review {name} and the relay decision it exercises")


def verify_probe_waits(probe, registry):
    capture = registry.get("probe-nested-capture")
    require(capture and capture.id in probe["evidence"] and capture.profile.suite == "ProbeCaptureReplayTest"
            and actions(capture) == ["Capture", "Acquire", "Reenter", "Return", "Verify"]
            and capture.checkpoints == ["nested", "checks"], "connection-check: review probe-nested-capture")
    # The direct claim and the wait behind another health check require different owners.
    for name, order in (("diagnostic-own-lease", "Open Request HandBack CheckAgain"),
                        ("diagnostic-busy-turn", "Open Compete Request HandBack HealthDone CheckAgain")):
        require(name in probe["evidence"] and name in registry and actions(registry[name]) == order.split()
                and registry[name].profile.suite == "PooledDiagnosticReplayTest"
                and registry[name].checkpoints == ["nested", "health", "later"],
                f"connection-check: review {name} and actual lease return")

    # The same actions can be blocked on two different resources. Require both the bound and the fault.
    for name, size, mode, control in (("diagnostic-last-place", 1, "reserved", "ReserveWait"),
                                      ("diagnostic-spare-place", 2, "allocator", "AllocatorWait")):
        case = registry.get(name)
        require(name in probe["evidence"] and case and case.profile.suite == "PooledDiagnosticReplayTest"
                and case.source == "PooledDiagnostic-" + control and case.profile.constants["Mode"] == mode
                and case.profile.bounds == {"connections": size}
                and actions(case) == ["Reserve", "BeginSetup", "Compete", "Request", "EndSetup /\\ setup' = \"handed\"",
                                       "HandBack", "HealthDone", "CheckAgain"]
                and case.checkpoints == ["nested", "health", "later"], f"connection-check: review {name} before pickup")

    # A callback may clear the preceding call's flag in every local phase. Keep each interrupt
    # on the same path as the positive control and observe the first socket as well as the peer.
    normal = "Pickup BeginLocal Capture Validate Prepare Support OpenRelay Decide Exit".split()
    for name, action, anchor in (("probe-capture", "Capture", "DeliveryRoute.captureEndpoint"),
                                 ("probe-address", "Validate", "MailerHelper.validateForInspection"),
                                 ("probe-prepared", "Prepare", "SmtpProbeRequest.fallbackSender"),
                                 ("probe-support", "Support", "SmtpConnectionProbe.withProvider"),
                                 ("probe-local-continue", None, "SmtpProbeRequest.read")):
        order = normal.copy()
        if action:
            order.insert(order.index(action), "Interrupt")
        require(anchor in probe["sources"] and name in probe["evidence"] and name in registry
                and registry[name].profile.suite == "ProbeStartupTest" and actions(registry[name]) == order
                and registry[name].checkpoints == ["connection", "next", "outcome"],
                f"connection-check: review {name} and {anchor}")

    # A caller can lose the work before pickup, lose the result afterwards, or lose
    # the interruption inside credentials. Each has a different Java barrier.
    startup = {
        "probe-inline": ("MailSendExecutor.submitConnectionCheck", "Pickup RequestToken TokenFailure Decide Exit Reject"),
        "probe-rejected": ("MailSendExecutor.claim", "Reject Pickup"),
        "probe-before-token": ("SmtpConnectionProbe.checkInterrupted", "Pickup Interrupt RequestToken Decide Exit"),
        "probe-session": ("ConnectionPropertyValues.visibleValue",
                          "Pickup VerifySession Interrupt ReadSettings Validate Prepare Support OpenRelay Decide Exit"),
        "probe-token-source": ("OAuth2AccessTokenResolver.captureAccessTokenProvider", "Pickup Interrupt ReadSource RequestToken Decide Exit"),
        "probe-token-failure": ("SmtpConnectionProbe.credentialFailure",
                                "Pickup RequestToken Interrupt TokenFailure Translate Decide Exit"),
        "probe-before-connect": ("SmtpConnectionProbe.connect", "Pickup RequestToken Interrupt TokenReady Connect Decide Exit"),
        "probe-invalid-interrupted": ("DeliveryRoute.describeFailure", "Pickup InspectDraft Interrupt Invalid Discover Decide Exit"),
        "probe-invalid-continue": ("SmtpConnectionProbe.failed", "Pickup InspectDraft Invalid Discover Decide Exit"),
        "probe-setup-interrupted": ("AngusProbeTransport.sendCommand",
                                    "Pickup RequestToken TokenReady Connect Interrupt SetupReply SetupWrite Cleanup Decide Exit"),
        "probe-setup-continue": ("AngusProbeTransport.simpleCommand",
                                 "Pickup RequestToken TokenReady Connect SetupReply SetupWrite Cleanup Decide Exit"),
    }
    for name, (anchor, order) in startup.items():
        require(anchor in probe["sources"], f"connection-check: missing {anchor}")
        require(name in probe["evidence"] and name in registry and registry[name].profile.suite == "ProbeStartupTest"
                and actions(registry[name]) == order.split(), f"connection-check: review {name} startup schedule")

    # Derive the insertion points from the model steps, not the Java input names.
    # An input grouping two steps can hide a wait in the middle.
    boundaries = [
        ("Release", "MailerImpl.withConnectionCheck", "probe-wait", "probe-retired"),
        ("Enter", "MailSendOperations.enter", "probe-admission-interrupt", "probe-admission-retired"),
        ("Receive", "AngusRecipientProbe.checkRecipients", "probe-reply", None),
        ("Reset", "AngusRecipientProbe.resetTransaction", "probe-reset", None),
        ("Close", "AngusProbeTransport.closeProbe", "probe-close", None),
        ("Return", "MailSendOperations.finished", "probe-return", None),
        ("Finish", "MailerImpl.inspectAllRoutes", "probe-finish", None),
    ]
    for name in ("probe-normal", "probe-drain"):
        require(name in probe["evidence"] and name in registry and registry[name].profile.suite == "ProbeHandoffTest",
                f"connection-check: missing {name} in the probe replay")
    path = actions(registry["probe-normal"])
    require(path == [row[0] for row in boundaries] + ["Publish"],
            f"review probe waits and their interruption schedules: {path}")
    require("SmtpProbeRequest.all" in probe["sources"], "connection-check: missing SmtpProbeRequest.all at Publish")
    admission = path[:path.index("Enter") + 1]
    skipped = [*admission, "Finish", "Publish"]
    require(actions(registry["probe-drain"]) == ["RequestClose", *skipped, "Drain"],
            "probe-drain: require a pending shutdown during admission")
    require_probe_event(probe, registry, "probe-admitted-retirement", path, len(admission), "Retire")
    for name, retirement in (("probe-close-stage", "Retire"), ("probe-close-initiator", "RequestClose"),
                             ("probe-close-member", "CloseMember")):
        order = ["Release", "Enter", "Receive", "Reset", retirement, "Close", "Return", "CheckPeer", "Finish", "Publish"]
        expected = ["peer", "recipient", "reset", "destination", "outcome"]
        if retirement == "RequestClose":
            order.append("Drain")
            expected = ["during", *expected, "after"]
        case = registry.get(name)
        require(case and name in probe["evidence"] and case.profile.suite == "ProbeHandoffTest"
                and actions(case) == order and case.checkpoints == expected, f"connection-check: review {name}")
    # A correct first report cannot establish that the inspection left the next relay alone.
    for name, sequence in (
            ("probe-stop-peer", "Release Enter Interrupt Receive Reset Consume Return CheckPeer Finish Publish"),
            ("probe-visit-peer", "Release Enter Receive Reset Close Return CheckPeer Finish Publish")):
        require(name in probe["evidence"] and name in registry and actions(registry[name]) == sequence.split()
                and registry[name].checkpoints == ["peer", "recipient", "reset", "destination", "outcome"],
                f"connection-check: review {name} and peer effect")
    for index, (action, anchor, interrupt, retire) in enumerate(boundaries):
        require(anchor in probe["sources"], f"connection-check: missing {anchor} at {action}")
        # A skipped route releases only the initiating scope. After entry the exchange must finish too.
        if index < len(admission):
            require_probe_event(probe, registry, retire, skipped, index, "Retire")
            require_probe_event(probe, registry, interrupt, skipped, index, "Interrupt")
        else:
            require_probe_event(probe, registry, interrupt, path, index, "Interrupt")


def require_probe_event(probe, registry, name, path, index, event):
    require(name in probe["evidence"] and name in registry, f"connection-check: missing {name}")
    expected = path[:index] + [event] + path[index:]
    schedule = registry[name]
    require(actions(schedule) == expected and schedule.profile.suite == "ProbeHandoffTest",
            f"{name}: require {event} before {path[index]} in the probe replay")


def verify_listener_waits(offer, registry):
    # Dispatch keeps one queued state. Exercise every Java realization of it separately.
    for barrier, anchor in (("", "CapacityInvocation.run"), ("fifo", "MailSendAdmission.awaitTurn"),
                            ("install", "MailSendAdmission.armExpiry"), ("recheck", "CapacityInvocation.prepareAndInvoke")):
        require(anchor in offer["sources"], f"listener-offer: missing {anchor}")
        for event in ("pause", "close"):
            name = "publication-" + (barrier + "-" if barrier else "") + event
            require(name in offer["evidence"] and name in registry, f"listener-offer: missing {name}")
            inputs = registry[name].inputs.split()
            prefix = ["schedule", barrier, event] if barrier else ["schedule", event]
            require(inputs[:len(prefix)] == prefix and registry[name].profile.suite == "ListenerPublicationTest",
                    f"{name}: require {event} at {anchor}")


def verify(catalog):
    waits = catalog["waits"]
    reviewed = catalog["sources"]
    require(waits and set(catalog["dependencies"]) == ARTIFACTS, "incomplete wait or dependency inventory")
    registry = cases()
    replay_suites = {case.profile.suite for case in registry.values()} & TEST_MODULES.keys()
    require(TEST_MODULES.keys() == (METHODS.keys() | PROBE_HANDOFF.keys() | replay_suites),
            "review boundary evidence inventory")
    require(TEST_MODULES.keys() == set().union(*JAVA_BOUNDARIES.values()), "unregistered Java boundary")
    evidence = {key for key, case in registry.items() if case.model in
                {"ExecutionDependencies", "SharedClose", "ProbeHandoff", "ProbeStartup", "PooledDiagnostic", "ProbeCapture",
                 "CoreDemand", "PinRoute"}
                or case.profile.driver == "publication"}
    require(REQUIRED.keys() == waits.keys(), f"Review wait inventory {REQUIRED.keys() ^ waits.keys()}")
    daemon = verify_daemon_waits(waits, registry)
    covered = set()
    affected = {}
    for name, wait in waits.items():
        require(re.fullmatch(r"[a-z][a-z-]*", name), f"invalid contract {name}")
        for field in ("caller", "holds", "needs", "sharing", "release", "assumption"):
            require(isinstance(wait[field], str) and wait[field].strip(), f"{name}: missing {field}")
        java = wait.get("java", [])
        require(wait["sources"] and (wait.get("evidence") or java), f"{name}: missing source or evidence")
        require(set(java) == JAVA_BOUNDARIES.get(name, set()), f"{name}: missing or unknown Java coverage {java}")
        for producer in wait["producers"]:
            require(producer in waits, f"{name}: unknown producer {producer}")
        missing = REQUIRED[name] - set(wait["producers"])
        require(not missing, f"{name}: missing producers {missing}")
        require(bool(wait["producers"]) or wait.get("external") is True,
                f"{name}: identify the external source of progress")
        for case in wait.get("evidence", []):
            require(case in evidence or (case in daemon and registry[case].profile.driver == name),
                    f"{name}: unknown evidence {case}")
            covered.add(case)
        for anchor in wait["sources"]:
            owner, method = anchor.split(".")
            require(owner in reviewed, f"{name}: unreviewed source {anchor}")
            affected.setdefault(owner, {}).setdefault(name, set()).add(method)
    verify_handoffs(waits, registry)
    require(covered == evidence | daemon, f"missing evidence for {(evidence | daemon) - covered}")
    require(affected.keys() == reviewed.keys(), "orphaned source entry")
    verify_sources(affected, reviewed)


def verify_sources(affected, reviewed):
    # Cover the whole compilation unit so changes to helpers, guards and monitor scopes
    # trigger review too. Universal newlines keep Windows and Unix checkouts equivalent.
    changes = []
    for owner, contracts in affected.items():
        source = (SOURCE_DIRECTORIES.get(owner, SOURCES) / (owner + ".java")).read_text(encoding="utf-8")
        for name, methods in contracts.items():
            for method in methods:
                # Match a declaration in the reviewed sources. A call such as
                # operations.beginEmail(attempt) cannot supply a missing declaration.
                # A return type may contain spaces after commas, as in Map<Session, PoolConnectionObserver>.
                result_type = r"[\w.<>?\[\]]+(?:,[ \t]*[\w.<>?\[\]]+)*"
                # Match the abstract probe-aware wrap contract separately from the convenience
                # overload. Only the optional status and close observations have default bodies.
                abstract = owner == "SessionPropertyReader" or (
                    owner == "AuthenticatedSocksSocketProvider" and method in {"wrap", "observe", "requireActiveSetup"})
                body = r";" if abstract else r"\{"
                declaration = (rf"^[ \t]*(?:@\w+\s+)*(?:(?:public|protected|private|static|final|synchronized|default)\s+)*"
                               rf"(?:<[\w., \t]+>\s+)?{result_type}\s+{re.escape(method)}\s*"
                               rf"\([^;{{}}]*\)\s*(?:throws [\w.,\s]+)?\s*{body}")
                require(re.search(declaration, source, re.MULTILINE), f"{name}: missing {owner}.{method}")
        digest = hashlib.sha256(source.encode("utf-8")).hexdigest()
        if digest != reviewed[owner]:
            changes.append(f"{owner} {digest} affects {', '.join(contracts)}")
    require(not changes, "Review waits before recording new source digests:\n" + "\n".join(changes))


def verify_dependencies(catalog, jars):
    for name, version in catalog["dependencies"].items():
        matches = [jar for jar in jars if re.match(rf"{re.escape(name)}-\d.*\.jar$", jar)]
        require(matches == [f"{name}-{version}.jar"],
                f"Review dependency {name} and the waits it can affect. Expected {version}, found {matches}")


def resolved_jars(report, run):
    root = ET.parse(report).getroot()
    verify_suite("ExecutionDependenciesTest", root, run)
    paths = root.findall("properties/property[@name='surefire.test.class.path']")
    require(len(paths) == 1 and paths[0].get("value", "").strip(), "missing or ambiguous Java dependency classpath")
    return [Path(path).name for path in paths[0].get("value").split(os.pathsep)]


def graph(catalog):
    """These are possible dependencies across configurations. A cycle still needs a feasible schedule."""
    lines = ["digraph waits {"]
    for name, wait in catalog["waits"].items():
        lines.append(f'  "{name}";')
        lines.extend(f'  "{name}" -> "{producer}";' for producer in wait["producers"])
    return "\n".join([*lines, "}"])


def boundary_suites(include_cli):
    return {suite: module for suite, module in TEST_MODULES.items() if include_cli or module != "cli-module"}


def report_path(module, suite):
    folder = MODULES / module / "target/surefire-reports"
    expected = folder / f"TEST-{qualified_class(suite)}.xml"
    require(list(folder.glob(f"TEST-*.{suite}.xml")) == [expected],
            f"missing, misplaced or ambiguous report for {module}/{suite}")
    return expected


def verify_boundary_reports(run, include_cli=False):
    selected = boundary_suites(include_cli)
    for suite, module in selected.items():
        report = ET.parse(report_path(module, suite)).getroot()
        verify_boundary_report(suite, report, run)
        for test in report.findall("testcase[skipped]"):
            print(f"Platform skip {suite}.{test.get('name')} ({skip_reason(test.find('skipped'))})", file=sys.stderr)
    return len(selected)


def verify_boundary_report(suite, report, run):
    require(suite in TEST_MODULES, f"unknown boundary suite {suite}")
    verify_suite(suite, report, run)


def skip_reason(skipped):
    # Surefire can put the JUnit assumption in the first line of the stack trace.
    message = skipped.get("message")
    if message is not None:
        return message
    aborted = "org.opentest4j.TestAbortedException"
    if skipped.get("type") == aborted and skipped.text:
        first = skipped.text.splitlines()[0]
        if first.startswith(aborted + ": "):
            return first.removeprefix(aborted + ": ")
    return None


def passed_or_unavailable(suite, test):
    if any(test.find(name) is not None for name in
           ("failure", "error", "flakyFailure", "flakyError", "rerunFailure", "rerunError")):
        return False
    skipped = test.findall("skipped")
    if not skipped:
        return True
    method = test.get("name")
    if method == "signalShutdownKeepsItsConventionalExitStatus" and os.name != "nt":
        return False
    reason = PROCESS_ASSUMPTIONS.get((suite, method))
    return reason and len(skipped) == 1 and skip_reason(skipped[0]) == "Assumption failed: " + reason


def verify_suite(suite, report, run):
    stamps = report.findall("properties/property[@name='execution.replayRun']")
    require(isinstance(run, str) and run.strip() and len(stamps) == 1 and stamps[0].get("value") == run,
            f"stale report for {suite}")
    identity = qualified_class(suite)
    require(report.tag == "testsuite" and report.get("name") == identity, f"wrong suite identity for {suite}")
    # Required observations establish this gate's scope, not the selector syntax.
    # A filtered run is sufficient only when it contains every required witness.
    tests = report.findall("testcase")
    counts = dict(tests=len(tests), errors=0, failures=0, skipped=len(report.findall("testcase[skipped]")))
    for name, count in counts.items():
        require(name not in report.attrib or report.get(name) == str(count), f"inconsistent {name} in {suite}")
    for output in report.findall("system-out"):
        require(not re.search(r"^SJM-REPLAY ", output.text or "", re.MULTILINE), f"unassigned replay marker in {suite}")
    require(all(test.get("classname") == identity for test in tests), f"wrong testcase identity for {suite}")
    require(tests and all(passed_or_unavailable(suite, test) for test in tests), f"incomplete coverage for {suite}")
    names = [test.get("name") for test in tests]
    require(all(names) and len(names) == len(set(names)), f"missing or duplicate testcase name for {suite}")
    expected = required_cases(suite)
    replays = {name for name, case in cases().items() if case.profile.suite == suite}
    require(expected or replays, f"missing boundary evidence obligation for {suite}")
    missing = expected - set(names)
    require(not missing, f"missing boundary handoff evidence in {suite}: {sorted(missing)}")
    observed = []
    for test in tests:
        output = "\n".join(block.text or "" for block in test.findall("system-out"))
        markers = re.findall(r"^SJM-REPLAY ([a-z0-9-]+)\r?$", output, re.MULTILINE)
        if replays:
            require(len(markers) == 1, f"missing or duplicate replay marker in {suite}: {test.get('name')}")
            if suite in {"CoreDemandTest", "PinRouteTest"}:
                # The Java driver selects these cases in manifest order. A set of markers alone permits a swap.
                order = [case for case in parse_json((FIXTURES / "manifest.json").read_text(encoding="utf-8")) if case in replays]
                require(len(order) == len(replays) and set(order) == replays, f"invalid replay manifest for {suite}")
                expected_name = f"replay(ExecutionScenario)[{order.index(markers[0]) + 1}]" if markers[0] in replays else None
                require(test.get("name") == expected_name, f"misplaced replay marker for {suite}: {markers[0]}")
            observed.extend(markers)
        else:
            require(not markers, f"unexpected replay marker in ordinary suite {suite}")
    require(len(observed) == len(set(observed)) and set(observed) == replays,
            f"missing, repeated or unexpected replay evidence in {suite}: {sorted(replays - set(observed))}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    output = parser.add_mutually_exclusive_group()
    output.add_argument("--graph", action="store_true", help="Print possible wait dependencies in DOT format")
    output.add_argument("--list-tests", action="store_true", help="List ordinary suites to add to the Java replay selection")
    parser.add_argument("--include-cli", action="store_true", help="Include daemon suites in selection and report checks")
    parser.add_argument("--report", type=Path, help="Surefire XML from the current ExecutionDependenciesTest run")
    parser.add_argument("--run-id", help="The execution.replayRun value passed to Surefire")
    args = parser.parse_args()
    if bool(args.report) != bool(args.run_id):
        parser.error("supply --report and --run-id together")
    if args.list_tests and args.report:
        parser.error("--list-tests cannot verify reports")
    if args.list_tests:
        print(",".join(suite for suite in boundary_suites(args.include_cli) if required_cases(suite)))
        return
    catalog = read()
    try:
        verify(catalog)
        if args.report:
            require(args.report.resolve() == report_path("simple-java-mail", "ExecutionDependenciesTest").resolve(),
                    "expected the main module ExecutionDependenciesTest report")
            verify_dependencies(catalog, resolved_jars(args.report, args.run_id))
            count = verify_boundary_reports(args.run_id, args.include_cli)
            verify_compiled_decisions(MODULES / "simple-java-mail/target/classes")
    except (OSError, ValueError, ET.ParseError, subprocess.TimeoutExpired) as error:
        sys.exit(str(error))
    if args.graph:
        print(graph(catalog))
    else:
        suffix = f", {count} boundary suites, resolved dependencies and {len(DECISIONS)} compiled methods" if args.report else ""
        print(f"Checked {len(catalog['waits'])} waits against {len(catalog['sources'])} source files{suffix}")


if __name__ == "__main__":
    main()
