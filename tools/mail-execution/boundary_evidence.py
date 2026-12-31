"""Minimum behavioral witnesses for wait contracts, not a census of JUnit tests.

Keep the named replay inventory in scenarios.py. These entries cover additional
Java boundaries: method names are the existing Surefire evidence identifiers;
tuples require every listed parameter index. Review an entry when its assertion
or variants change. Adding unrelated tests creates no new obligation here.
"""

DAEMON_SUITES = (
    "DaemonAdmissionReplayTest", "DaemonExecutionAdmissionTest", "RequestLedgerTest", "DaemonControlSaturationProcessTest",
    "DaemonMailerRegistryReplayTest", "DaemonMailerRegistryTest", "DaemonExistingMailerLeaseTest",
    "DaemonMailerRegistryEvictionTest", "DaemonMailerRegistryShutdownTest",
    "DaemonShutdownReplayTest", "DaemonShutdownTest", "DaemonShutdownNetworkTest", "DaemonBoundedShutdownProcessTest",
    "DaemonShutdownRelayTest")

PACKAGES = {
    "org.simplejavamail.internal.util": ("MailTransportLifecycleResolverTest",),
    "org.simplejavamail.internal.util.concurrent": ("MailSendControlTest",),
    "org.simplejavamail.internal.authenticatedsockssupport.socks5client": ("SocksSocketProviderTest",),
    "org.simplejavamail.internal.mailprovider.angus": (
        "ProbeSocketHandoffTest", "AngusProbeTlsObserverTest", "AngusSslSocketFactoryTest"),
    "org.simplejavamail.internal.clisupport.daemon": DAEMON_SUITES,
    "org.simplejavamail.batch": ("BatchTransportExecutorShutdownTest", "BatchShutdownContractTest", "BatchPickupContractTest"),
    "org.simplejavamail.internal.batchsupport": (
        "PoolRegistryReentryTest", "BatchSupportTest",
        "PoolIdleExpiryTest", "ClaimObservationOwnershipTest", "BatchTransportSelectionTest", "LifecycleDelegatingTransportImplTest"),
    "org.simplejavamail.mailer.failover": (
        "ZeroWaitPoolContractTest", "PoolAllowanceProgressTest", "RetainedPoolProgressTest",
        "FailoverProviderContractTest", "PoolCallbackCloseTest"),
    "org.simplejavamail.mailer.retry": ("RetryProviderBoundaryContractTest",),
    "org.simplejavamail.mailer.internal.ratelimit": ("MailSendRateLimiterTest", "MailerSendingLimitsTest"),
    "org.simplejavamail.mailer.internal.util": ("MailTransportAdapterResolverTest",),
}

# Exercise connection and recipient checks at both entry monitors and both scope returns.
# Recipient count, RSET and QUIT vary independently.
PROBE_HANDOFF = {
    "DeliveryRouteInspectionTest": (
        "providerLookupAfterInvalidDraftCannotRestartAnInterruptedInspection(boolean)",
        "interruptedDuringSessionAccessSkipsCredentials(boolean)",
        "interruptedDuringTokenRequestSkipsTheNextRelay(boolean)",
        "executorFailureOnlyWinsBeforePickup(boolean)",
        "intermediateRetirementAfterAdmissionLetsTheLastRelayFinish(boolean)"),
    "SmtpConnectionProbeTest": (
        "interruptAfterOneAnswerStopsTheNextCheckAndPreservesEarlierEvidence(int)",
        "connectionCheckInterruptedDuringQuitKeepsFindingsWithoutSuccess(boolean)",
        "interruptionWhileReturningTheScopeCannotBeHiddenBySuccessfulCleanup(boolean)",
        "interruptDuringCleanupRetainsTheReplyAndPreventsSuccess(String)"),
}

METHODS = {
    "MailSendRetrySchedulingTest": (
        ("twoReadyAlarmsResumeOnlyTheirOwnLiveTickets(boolean, boolean)", 4),
        ("aLateAlarmCannotDispatchAWithdrawnRetryWhileItsReporterWaits(PeerActivation)", 3),
        "aRetryTimerUsesOnlyTheDelayRemainingAfterParking",
        "timerRejectionBeforeCancellationRetainsTheRefusalAndTheSchedulerFailure",
        "aRetryNeverCompetesWithItsOwnWorkerForTheOnlyPlace",
        "anOldTimerCannotRejectOrStartItsSuccessor",
        "aLateExecutorTaskCannotRunTheNextRetryTurn",
        "anExecutorThrowingAfterInlineResumptionCannotRetireTheNextTicket",
        "lateCancellationCannotRewriteARejectedRetryWaitingForReporting"),
    "MailSendCleanupControlTest": (
        ("recordingFailureStillRetiresTheAttempt(boolean, boolean, boolean, boolean)", 8),
        "aFailedHistoryUpdateCannotCancelARetainedRetry",
        "aFailureRecordingRetryDiagnosticsCannotSkipClosingTheRetainedRoute",
        "cancellationDuringCleanupKeepsTheLatestAcceptanceInsteadOfAnEarlierRetryRefusal"),
    "CheckedProviderExitTest": (
        ("theNextEmailCanUseTheWholeReplayBudget(String, boolean)", 8),
        ("sharedDisposalCannotChangePublishedReceipts(String, boolean)", 4),
        ("discoveryPreservesUncheckedFailuresAndErrors(boolean)", 2),
        "anEnteredCustomMailerStillOwesAnOutcome"),
    "CheckedLifecycleAdapterTest": (
        ("theProviderExitSettlesOnlyItsOwnSend(String, boolean, Throwable)", 24),
        ("sharedSetupRetainsItsPrimaryAndDisposalFailures(String, boolean, boolean)", 7),
        ("reportingCannotPreventFailoverAfterAGenuineConnectFailure(String)", 2),
        ("aProviderErrorStillPropagatesAfterCleanup(String)", 4)),
    "MailTransportLifecycleResolverTest": (
        ("undeclaredConfigurationFailureCannotEscapeItsOwner(String)", 7),
        ("aFailedPhysicalAbortCannotBlockOtherStopActions(boolean)", 2),
        "aFailedSecondObserverStillDetachesTheFirstOne",
        "oneMatchingAdapterStillReturnsItsExactAbortAction",
        "conflictingAbortAdaptersIdentifyBothImplementationsWithoutAborting"),
    "CheckedProviderSetupTest": (
        ("anAcquiredTransportMustAlwaysBeDisposed(String, boolean)", 7),),
    "CheckedProviderTelemetryTest": (
        ("theProviderChildKeepsTheSameJakartaMailFactsAsTheOutcome(boolean)", 2),),
    "ReportingFailureTest": (
        ("theSecondObserverAndCallerKeepTheProviderResult(boolean, boolean)", 4),
        ("reportingARefusalOrRecoveryCannotChangeTheRetry(String, int)", 3),
        ("aFailedWarningCannotStrandTheNextProgressObserver(boolean)", 2),
        ("tracingCannotUndoAcceptanceOrPreventClosingTheSharedConnection(String, boolean)", 5)),
    "BufferedWorkerStartupTest": (
        "failedStarterRetiresEveryBufferedCheck",),
    "MailSendExecutorTest": (
        "interruptionDuringWorkerTurnoverKeepsOneHandoffAndRestoresTheFlag",),
    "MailSendAdmissionTest": (
        ("survivingWaitersKeepTheirOrder(String, String)", 4),
        "withdrawingTheSecondWaiterKeepsTheFirstRetryAheadOfNewArrivals",
        "aQueuedRetryKeepsItsTurnWhenShutdownRevokesTheLastReservation",
        "theAlarmUsesTheRemainingGrantTimeAndTheLastTickCanStillBeSpent"),
    "MailSendControlTest": (
        "interruptedCloseStillFencesTheRunningActionAndRestoresInterruption",),
    "BatchSupportTest": (
        "startupLoggingCannotReplaceAnEngineThatHasAlreadyAcceptedAnotherMember",),
    "PoolRegistryReentryTest": (
        ("comparingAKeyCannotPublishAnotherMemberInTheSameRegistry(boolean)", 2),
        ("onlyAnInlineBorrowRunsInsideTheConfigurationComparison(boolean)", 2),
        "comparingAKeyCanInitiateShutdownWhileAnotherRegistrationIsWaiting",
        "comparingAnEqualKeyCannotAdvanceAnotherBorrowersTurn",
        "lookupCannotRetireAnAddressedMemberOrBlockAnIndependentShutdown",
        "aThrowingComparisonCannotLeaveASelectableButUnaddressableMember",
        "anEscapingComparisonFailureAllowsAnUnchangedRetry"),
    "MailerSessionOwnershipTest": (
        "aBoundPeerCannotReadTheSessionAfterItsReplacementTakesOver",
        ("closingPeerCannotLendItsSettingsWhileAnotherSendKeepsItRegistered(boolean)", 2),
        ("peerShutdownDrainsAnAdmittedOwnerLookup(boolean)", 2),
        ("failedOwnerLookupReleasesThePeerAndPreservesTheFailure(boolean)", 2),
        ("failedOwnerRemovalAndRecoveryBlockOnlyTheAffectedProperties(boolean)", 2),
        ("aSecondFailedReleaseCannotFreeAnEarlierOwner(boolean, boolean)", 4),
        ("ownershipCallbacksCannotHandTheSamePropertiesToAnotherBuilder(boolean)", 2),
        "equalButIndependentPropertiesCanBeClaimedDuringAnotherBuild",
        ("failedMarkerWriteCanBeRetiredOnlyBySuccessfulCleanup(boolean)", 2)),
    "BorrowedExecutorCloseTest": (
        ("eachWaitFromTheSameBorrowerCanBlockAReverseClose(boolean)", 2),
        ("synchronousObserversCanFormACycleEvenWithASpareWorker(boolean, boolean)", 4),
        ("aChainOfSynchronousCallersCanNeedTheLastWorkerForAQueuedSend(boolean)", 2),
        ("retainedStagesAndSelectedPeersParticipateInBothCloseOrders(boolean, boolean)", 4),
        "aWaiterNoLongerConsumesCapacityAfterAnIndependentReporterTakesOver",
        ("aParkedRetryOnlyNeedsTheWorkerItWillUse(boolean, boolean)", 3),
        ("joiningShutdownCanBlockItsLauncherOrLiveSettingsReader(boolean, boolean)", 4),
        "nestedCloseCallsOnTheSameWorkerNeedOnlyOneSpareWorker",
        ("onlyAnUnclaimedTurnStillDependsOnTheSubmittingWorker(Pickup)", 3)),
    "PooledDiagnosticTest": (
        ("connectionSetupCannotWaitForTheHealthCheckBehindIt(int)", 2),
        "tokenLookupCannotStartChecksEvenOnAnotherMailer",
        "healthCheckCannotWaitForItsOwnConnection",
        "recipientProbeCannotWaitForAHealthCheckThatNeedsItsConnection",
        "spareCapacityDoesNotChangeTheRuleOrLeakItToAnIndependentWorker",
        "aDedicatedConnectionDoesNotBlockChecks",
        "inlineExecutorReportsTheRefusalAndNestedReturnKeepsTheOuterLease",
        "lazyBatchSourceIsGuardedOnlyAfterBorrowing",
        ("attachmentReadCannotStartDiagnosticsWhileSubmissionOwnsTheLease(boolean)", 2),
        "standaloneLeaseDoesNotPermitAHiddenWaitOnAnotherMailer"),
    "BatchShutdownContractTest": (("reentrantViewsFollowExactlyOneLaunchAttempt(boolean)", 2),),
    "BatchPickupContractTest": (("theExecutingCallbackOwnsTheLeaseUntilItReturns(boolean, PickupExecutor)", 42),),
    "ReporterStartupTest": (
        "recoveringAWorkerPicksUpEachTerminalActionOnce",
        ("oneFailureKeepsTheCancellationAndTheStartupError(boolean)", 2),
        ("anotherCancellationCanArriveDuringOrAfterFailedStartup(boolean)", 2),
        ("shutdownCanStartTheReporterAfterRepeatedDenial(boolean, boolean)", 4)),
    "MailerShutdownContractTest": (
        ("shutdown(Schedule)", 19),
        ("openConnectionLookupRetainsTheCallerAndItsEnclosingMailer(boolean)", 2),
        ("theFirstAlarmStartsInsideTheAdmittedOperation(TimedEntry)", 6),
        "cancellingAQueuedSendRetainsTheCallerOnlyUntilReporterHandoff",
        ("interruptionReadProtectsOnlyAnAdmittedConnectionCheck(boolean)", 2),
        ("connectionCheckDuringInheritedPropertyRead(boolean)", 2)),
    "MailerPickupContractTest": (
        "rejectionAfterPickupBeforeTokenLookupCannotReplaceTheWorker",
        ("onlyTheWinningWorkerMayAct(Operation, PickupExecutor)", 126),
        ("onlyAnAcceptedCheckMayRunAfterTheFactoryDeclinesItsFirstWorker(Operation, boolean)", 10),
        ("onlyAnAcceptedProbeMayRequestCredentialsWhenTheBusyWorkerReturns(boolean)", 2)),
    "PickupControlContractTest": (
        ("retryKeepsTheOriginalRefusalUnlessTheNextAttemptWins(PickupExecutor)", 21),
        ("onlyAClaimedGrantCanHoldTheLastPlace(PickupExecutor)", 21)),
    "ExecutionScenarioTest": (
        "equalProbeOutcomesCannotHideSwappedInterrupts", "admissionCannotBeReplayedAtTheDiagnosticLock",
        "retirementCannotChangeOwnerOrMoveAcrossTheRecipientReply"),
    "ProbeAuthenticationReplyTest": (
        ("theReplyAndTheWorkerStopAreIndependent(Reply, boolean, boolean, boolean, boolean)", 26),
        "aSuccessfulProviderRetrySupersedesTheFirstRefusal"),
    "ProbeCleanupReplyTest": (
        ("theQuitReplyIsIndependentOfTheUnfinishedCommand(Outstanding, String, boolean, boolean, int)", 48),
        ("aGreetingRefusalStaysPrimaryWhenAngusQuitsDuringSetup(int)", 2),
        ("aStopAtDestinationReturnRetainsAnEarlierProblem(int)", 3),
        "aStoppedGreetingDoesNotStartOptionalQuitOrHideTheRefusal"),
    "ProbeReplyBoundaryTest": (
        ("nestedQuitRecordsReadAndPhysicalCloseFailures(boolean, boolean)", 3),
        ("nestedCloseRetainsTheSignal(String, boolean, boolean, boolean, boolean)", 10),
        ("aLocalStopAfterPositiveStartTlsDoesNotBlameCertificates(boolean, boolean)", 4),
        ("aLocalStopBeforeLoginDoesNotBlameCredentials(boolean, boolean, boolean)", 8)),
    "ProbeProxyInterruptionTest": (
        ("anInterruptedFactoryRetainsTheCurrentOwnersCleanup(int, boolean, boolean)", 6),
        ("theProxyFailureAndThePhysicalCloseHaveSeparateEvidence(boolean, boolean, Disposal, boolean, boolean)", 36),
        ("aThrowingDisposalLookupStillClosesTheProxyAfterLogin(boolean, boolean)", 4),
        "directProbeRestoresAnInterruptedFailureAndTheNextWorkerCheckStartsClean",
        ("onlyAnActiveProbeCanAskForTheNextStep(Stop, boolean, boolean)", 36)),
    "SocksSocketProviderTest": (
        "aConfirmedEarlierCloseReportsNoFailureAndDischargesDisposal",
        ("callbackHandoffsKeepTheStopAndCompleteOutstandingReplies(Signal)", 7),
        ("aFailedStatusLookupCannotDischargeDisposal(String)", 4),
        ("concurrentCloseClaimsDisposalBeforeCallingThePhysicalSocket(boolean)", 2),
        "statusAndCloseFailuresStayWithTheOriginalSetupFailure"),
    "SmtpSocketFactoryFallbackCharacterizationTest": (
        "sharedTlsFactoryKeepsSimultaneousProbesAndSendIndependent",
        ("aThrowingTrustCallbackReleasesItsSocketBeforeReturning(TransportStrategy, boolean)", 4)),
    "ProbeSocketHandoffTest": (
        "aStatusProblemDuringFinalCleanupDoesNotClaimTheCloseFailed",
        "aLateDisposalCannotReenterTheDetachedProbe",
        ("onlyASameProbeRetryRetainsAWarningFromTheEarlierAttempt(boolean)", 2),
        ("aFailedHandoffReportsOnlyTheDisposalItOwns(boolean, boolean, boolean)", 6),
        ("onlyAnOrdinarySendTransfersThePhysicalSocketBeforeWrapping(boolean)", 2),
        "aDifferentThreadsInterruptCannotStopThisInspection",
        ("noSocketEscapesAnInterruptedHandoff(String)", 5)),
    "AngusProbeTlsObserverTest": (("metadataCannotEraseAnInterruptionOrChangeTheVerifierDecision(String)", 4),),
    "AngusSslSocketFactoryTest": ("failedTrustPreservesTheCauseAndClosesThroughTheWrapper",
                                  ("interruptedWrapDisposesOnlyWhatTheProbeOwns(boolean, boolean)", 4)),
    "ProbeFactoryInterruptionTest": (
        ("aStoppedFactoryCannotAuthorizeTheNextRelay(boolean, Boolean)", 6),
        ("aFailedWrapperCannotLoseTheStopDuringClose(boolean)", 2)),
    "ProbeInterruptionContractTest": (
        "theSameWorkerCanStartAFreshProbeAfterAnInterruptedGreeting",
        ("stopBeforeReplyCannotBeConsumedByTheRead(Execution, Route, Probe, BeforeRead)", 24),
        ("onlyAnActiveProbeCanBeginAnotherSetupCommand(String)", 6),
        ("inspect(Execution, Route, Probe, Event, boolean)", 212),
        ("quitWriteAfterEhloCannotRestartTheInspection(boolean)", 2),
        ("resetWriteAfterMiddleRefusalPreservesTheReplyAndInterruption(boolean)", 2)),
    "MailSendRetryHandoffTest": (
        "cancellationBeforeADeclinedWorkerIsRecheckedAfterEnqueue",
        "rejectedRetryKeepsItsPlaceWhenWorkerExitsBeforeReporting",
        "cancellationRemovesQueuedTaskWhileOriginalFactoryStillBlocked",
        "cancellationBeforeEnqueueWorkerOnTime",
        "cancellationBeforeEnqueueWorkerLate",
        "secondTurnStartupFailureBeforeStart",
        "secondTurnCancellationBeforeRead",
        "secondTurnStartupFailureAfterRead",
        "thirdTurnStartupFailureAfterRead",
        "secondTurnCancellationAfterRead",
        "thirdTurnCancellationAfterRead",
        "secondTurnDeadlineAfterRead",
        "thirdTurnDeadlineAfterRead"),
    "MailSendInitialHandoffTest": (
        "cancellationDuringInitialHandoffWaitsForExecutorAcknowledgement",
        "deadlineDuringInitialHandoffWaitsForExecutorAcknowledgement",
        "queuedCancellationReportsBeforeTheBusyWorkerReturns",
        "inlineSuccessSurvivesInitialExecutorReturn",
        "inlineSuccessSurvivesInitialExecutorThrow",
        "inlineStoppedPickupSurvivesInitialExecutorReturn",
        "inlineStoppedPickupSurvivesInitialExecutorThrow",
        "completedRetrySurvivesTheInitialExecutorThrow",
        "initialRejectionBeforePickupIsReportedOnce"),
    "MailSendStartupHandoffTest": (
        "strandedReportFinishesBeforeExecutorRetirement",
        "cancelledStrandedReportFinishesBeforeExecutorRetirement",
        "timedOutStrandedReportFinishesBeforeExecutorRetirement",
        "directDeclineReturnsPlaceBeforeReporting",
        "cancelledDirectDeclineReturnsPlaceBeforeReporting",
        "timedOutDirectDeclineReturnsPlaceBeforeReporting",
        "factoryExceptionSurvivesStartupFailure",
        "factoryExceptionSurvivesCancellation",
        "factoryExceptionSurvivesDeadline",
        "stoppedRetryAfterPickupKeepsTheWorkerPlaceAndPriorReceipt"),
    "MailSendPeerStartupTest": (
        "peerStrandsBeforeCallerReturnsNull",
        "peerStrandsBeforeCallerThrows",
        "wrapperStartedBeforeThrowButCallerClaimsFailure"),
    "MailSendReportFirstTest": (
        "executorRetiresBeforeReportPickup",
        "reportPickupPrecedesExecutorRetirement",
        "completionPrecedesExecutorRetirement"),
    "PoolIdleExpiryTest": (
        "aLongLeaseGetsTheWholeIdleIntervalAfterReturn",
        "reusingTheSameConnectionRestartsItsIdleInterval",
        "creationAgeStillRetiresAnOldConnectionAfterAnActiveLeaseReturns",
        "coreConnectionsStillExpireAndAreReplenishedAsynchronously"),
    # Admission and retained route lifetimes while checks and callbacks wait.
    "ProbeSessionTest": (
        ("offlineCaptureRefusesChecksBeforeTheFirstRelay(Capture)", 2),
        ("retirementBeforeAdmissionOnlyStopsDependentRoutes(boolean)", 2),
        ("aProviderLookupCannotLoseInterruptionBeforeTheNextEffect(ProviderStep)", 3),
        ("failedTransportConstructionKeepsAnEarlierInterruption(boolean)", 2),
        ("aClosingRouteStillOwesAnAnswer(Owner)", 3),
        ("interruptedLookupStopsBothKindsOfProbe(Lookup)", 3),
        ("identicalSettingsWithoutInterruptionReachEveryRelay(Lookup)", 3),
        ("liveCaptureRefusesNestedChecksAndRestoresTheThreadAfterward(boolean)", 2),
        "returnFromTheSettingsGetterBeforeTestingEvenAnIndependentMailer"),
    "ProbeSettingsTest": (
        "unrelatedCheckIsRefusedBeforeInsideAndAfterTheInnerCopy",
        "validatorCanRunACheckAsSoonAsTheLiveCopyReturns",
        ("onlyTheSettingsCallbackCannotStartAnotherCheck(Copy)", 4),
        ("failingCopyRestoresTheEnclosingRule(boolean)", 2),
        ("interruptionSurvivesTheNextCallback(Boundary)", 4),
        "aConsumedStopPreventsCredentialAccess"),
    "DeliveryRouteInspectionTest": (
        "interruptionDuringAdmissionSkipsLoginForConnection",
        "interruptionDuringAdmissionSkipsLoginForRecipients",
        "retirementDuringAdmissionSkipsLoginForConnection",
        "retirementDuringAdmissionSkipsLoginForRecipients",
        "retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindingsForConnection",
        "retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindingsForRecipients",
        "interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLoginForConnection",
        "interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLoginForRecipients",
        "interruptDuringInitiatorReleasePreservesSuccessfulRoutesForConnection",
        "interruptDuringInitiatorReleasePreservesSuccessfulRoutesForRecipients",
        "interruptionDuringSecondConnectionReturnPreservesTheEarlierResult",
        "interruptionDuringSecondRecipientReturnPreservesAcceptanceAndReset",
        "bothScopesCanReturnNormally",
        ("bothClosingScopesDrainAtTheirOwnReturn(boolean, ReturnStop)", 6),
        ("anEarlierQuitRefusalSurvivesInterruptionAtDestinationReturn(boolean)", 2),
        "lateExecutorRejectionCannotDiscardASuccessfulSupplierReturn",
        "retiringAMemberBeforeTheReplyStillRequiresClose",
        ("closingAfterLastAnswerPreservesBothRows(boolean, boolean)", 4),
        ("executorRejectsWhileWorkerAlreadyOwnsTheProbe(boolean, boolean)", 4),
        ("aSuccessfulCallbackCannotLoseInterruptionBeforeTheNextCallback(LocalStep)", 7),
        ("uninterruptedLocalWorkStillChecksBothRelays(LocalStep)", 7),
        ("credentialSettingsCannotLoseAnInterruptBetweenProviderAndFixedToken(boolean)", 2),
        "routeCaptureCannotForgetAPreviouslyInterruptedCaller",
        "aDifferentWorkersInterruptedWaitStillAllowsTheNextRelay",
        "aPeerCanRequestInitiatorShutdownAndReturnFromItsCredentialCallback",),
    "SmtpConnectionProbeTest": (
        "unreadableExactFromPreservesEveryUnattemptedMailbox",
        "tokenReturnedWithInterruptSetCannotStartAConnection",
        "cancellingTheProbeFutureDoesNotLetShutdownSkipResetAndClose",
        "closingAdmissionDoesNotWaitForAnActiveProbeOnABorrowedExecutor",
        "aTokenSupplierCannotNestConnectionChecksAcrossTwoMailerLocks"),
    "MailerConnectionTestLifecycleTest": (
        ("connectionCheckHandoffCannotWaitForItsOwnShutdown(boolean)", 2),
        "connectionTestsAreRejectedWhileAcceptedSendsAreStillDraining",
        "queuedConnectionTestRechecksShutdownBeforeStartingConnectionWork",
        "applicationExecutorMayWaitForItsWorkerToFinishBeforeReturningFromExecute"),
    "RetryEntryScopeTest": (
        ("directConnectionCloseStillOwnsTheIntermediateMailer(boolean)", 2),
        "retryWorkProtectsItsOwnParticipantsUntilCleanupReturns",
        "retainingAPartialRouteRollsBackOnlyTheAcquiredPrefix",
        "closingARouteInsideItsHandoffStopsGuardingTheReleasedDelegates",
        ("startupRetainsOnlyTheCurrentOwnersThroughANestedFailedCheck(boolean)", 2)),
    # Real mixed-source progress, published room ownership and alarm succession.
    "MixedListenerProgressTest": (("neitherOutboxCanTakeEveryOpening(boolean)", 2),),
    "PublishedPoolRoomTest": (
        ("anOutstandingReadCannotEraseAnotherListenersInspection(boolean)", 2),
        ("theSecondSnapshotCanDiscoverAPeerThatAlreadyChanged(boolean)", 2),
        ("anotherInspectionCannotHideTheReturnOfABusyMember(boolean)", 2),
        "aPositivePoolNotificationBeforeAdmissionReopensCannotEraseTheOpening",
        "aRegistrationThatPausedDuringTheOpeningMustStartWithAFreshRead",
        "aFullEligiblePoolCannotUseSpareRoomOnTheSkippedRoute",
        "aPeerMayReopenButLosingBypassPermissionInvalidatesTheRoute",
        "recoveryOfThePrimaryRequiresANewRouteBeforeOfferingFallbackRoom",
        "openingDuringTheSharedReadSurvivesItsNegativeReply",
        "retiringAMemberCannotTransferItsOpeningToAReplacement",
        "aFailedInspectionInvalidatesRoomEvenWhenThePreviousPoolReopens",
        "aLateReadCannotPublishForANewGenerationOfGrantListeners",
        "aStalledSharedCheckLeavesTheLastPlaceAvailableToBulk"),
    "ListenerProgressTest": (
        ("resumingAnotherSourceCannotEraseADueGrantRefresh(boolean)", 2),
        "theEarlierRefreshSurvivesALaterDeadlineAndALateTimer",
        "retiringTheLastListenerDiscardsAnUndeliveredAlarm",
        "aPoolNotificationCanPassAFullGateWithoutTakingTheNextAdmissionTurn",
        ("aStableThirdSourceCanReceiveOrPassItsTurn(boolean)", 2)),
    "CapacityDispatchTest": (
        ("everyRegistrationUsesTheDispatchersOriginalDecisionLock(boolean)", 2),
        "closingWaitsForEnteredHandlersAndGrantCleanupButNeverForAnUnstartedHandoff",
        "closingDoesNotWaitForTheSnapshotTakenAfterSubscribing",
        "closingDoesNotRetireAHandlerWhenItsExecutorThrowsAfterStartingIt",
        "queuedHandoffsDoNotReserveTheOnlyOpeningOrPreventOtherRegistrationsFromUsingIt",
        "admissionHandlerCanUseTheNextTurnWhileAnotherListenerChecksThePool",
        "manyOutboxesShareABoundedSetOfWorkersAndEveryReadyOutboxGetsATurn",
        ("queuedWakeUpCannotEnterAfterMailerShutdownEvenBeforeDispatcherRetirement(boolean)", 2),
        "aWithdrawnTaskRetainsItsDispatchSlotUntilTheBorrowedExecutorDrainsIt",
        "wrappedSendExecutorCannotMakeAGrantWaitForItsOwnWorker",
        "retirementAccountsForAnAcquiredGrantBeforeCallbackEntry",
        ("steadyArrivalsDuringEverySuccessfulPoolCheckCannotStarveTheOutbox(boolean)", 2),
        ("withdrawingDuringThePoolRecheckReturnsThePlaceImmediately(boolean)", 2),
        "aFailedFinalCheckReturnsTheGrantBeforeWarningTheApplication",
        "retiredPoolInspectionCannotDelayAnotherRegistration"),
    "DispatchProgressTest": (
        "aPositivePoolCheckPreservesTheTurnOfTheOutboxThatSawAFullGate",
        "anOpeningBeforeSubscriptionStillReachesTheNewRegistration",
        "aReofferedTaskMustJoinBehindTheFirstWaiter",
        "aNewPoolRegistrationCanInspectWhileThePreviousWatchIsStillReading",
        "aBlockedWarningCannotOwnTheLastGrantOrStopAnIndependentSource"),
    "CapacityListenerModelTest": (
        ("aFailedExecutorHandoffFreesItsSlotAndFencesTheRetainedTask(boolean)", 2),
        "allSiblingOutcomesAndSignalsRespectTheReasonsForWaiting",
        "aRejectionFromAnOlderOfferCannotUndoAQueueWake",
        "everyPairOfGrantEndingsSeesTheRightNextOpening",
        ("poolRecoveryRestartsAnUnreadOutboxAfterTheFinalCheckFails(boolean)", 2),
        ("everyRoundOffersEachEligibleOutboxOneTurn(long)", 4),
        ("anOlderEmptyReadCannotCancelTheWorkOfferedAfterAWake(boolean)", 2)),
    # No-wait requests, cancellation ownership and retained-sender progress.
    "ZeroWaitPoolContractTest": (
        "aFullPoolRejectsWithoutWaitingForReleaseOrTryingAnotherRoute",
        ("aColdPoolCanOpenAndThenReuseItsOnlyConnection(boolean)", 2),
        "aZeroCapacityWaitStillAllowsCancellationDuringConnectionSetup"),
    "ClaimObservationOwnershipTest": ("claimObserverAssociationsStayScopedAcrossCancellationReuseAndFailure",),
    "PoolAllowanceProgressTest": (
        ("retainedSenderCanFinishAfterAnotherSendSelectedItsConnection(boolean)", 2),
        ("aWaitingRetryLetsTheSharedAccountProceed(RetryExit)", 3)),
    "RetainedPoolProgressTest": ("twoBatchesCanKeepSendingWhileHoldingEachOthersPreferredConnection",),
    "BatchTransportSelectionTest": (
        "losingTheChosenRegistrationBeforeBindingCannotPromoteAnAlternative",
        "retiringAndReusingTheSameSessionRequiresANewDeadlineCheck",
        "expiredBorrowerSkipsAnotherProviderCheck",
        "checkingANewMemberOfATimedClusterDoesNotBlockAnotherCluster",
        "lostPlaceIsDistinctFromExpiredClaimAndSelection",
        ("validationAndMembershipChangesShareTheOriginalBudget(boolean, boolean)", 4),
        "aSlowDeadlineCheckCannotHoldUpSelectionInAnUnrelatedCluster",
        "aBusyMemberExcludedDuringTheWaitCannotBeMistakenForTheChoice",
        ("selectionRejectsChangedOwnershipButNotAnUnrelatedRegistration(boolean)", 2),
        "anExcludedGroupReturnsItsMembersWithoutTakingATurnOrRenewingTheBudget",
        ("setupMayFinishLateButOnlyAnImmediateRequestCanStillUseIt(boolean, boolean)", 4),
        "cancellationBetweenSelectionAndClaimCreatesNothing",
        "memberJoiningDuringDeadlineValidationMustAlsoSupportAbort"),
    "MailerSendingLimitsTest": (
        ("bothProviderInvocationsConsumeRecipientAllowance(String)", 3),
        ("retainedEmailUsesTheSelectedMailersRecipientLimit(boolean)", 2),
        "resumedRetryReservesAllowanceBeforeBorrowingItsPinnedConnection",
        "cancellationDuringARetainedBatchWaitStopsBeforeTheNextEmailIsRead"),
    "MailSendRateLimiterTest": (
        "rateReentryChecksTheRecipientWindowAndCanBeCancelled",
        "aMissPreservesAgeWithoutTakingBackAnAlreadyGrantedTurn",
        "interruptionPreservesTheFlagAndRemovesTheWaitingReservation",
        "cancellationBetweenStopCheckAndTimedWaitCannotLoseTheWakeup",
        "cancelledLargeHeadDoesNotBlockASmallerFollowerOrConsumeItsAllowance",
        "slowPreparationCannotBankLaterReservationsAndSendsMayOverlapAfterCommit",
        "cancellationBeforeCommitLeavesNothingCharged",
        "publishedRoomProtectsAnExpensiveInvoiceEvenBeforeItRejoins",
        "abandonedPreparationReleasesAllowanceButClosingASubmissionDoesNotRefundIt"),
    # Time attribution must not move pool waiting into the rate or reporting owner.
    "PoolRateTimingTest": (
        ("onlyTimeBetweenReentryAndGrantCountsAsRateWaiting(int, int)", 4),
        ("expiryAfterGrantIsAcquisitionEvenForTelemetryAlone(boolean)", 2),
        ("losingATimingSampleDoesNotInvalidateTheTurn(boolean)", 2),
        "waitingForAnotherGrantConsumesNoBorrowingTime",
        ("stopIsAttributedToTheOwnerAtThatInstant(boolean)", 2),
        "progressOnlyStillPublishesOutsideTheLimiter"),
    "MailSendTelemetryDiagnosticsTest": (
        "anUnmeasuredPrimaryFailureDoesNotMoveIntoLaterCleanup",
        ("bothReportOrdersShareFrozenDurationsAndThePrimaryFailure(boolean)", 2),
        ("telemetryCapturesEveryFailurePhaseWithoutBuildingPublicDiagnostics(String, Consumer)", 8),
        "recoveredConnectionAndSubmissionFailuresDoNotSurviveIntoTheFinalReport"),
    # Route replacement, lost openings and retained policy during a later claim.
    "PoolCapacityWatchTest": (
        "aFailedFirstSnapshotStillObservesPrimaryRecovery",
        "losingTheFallbackDuringSubscriptionKeepsThePrimaryRecoverySignal",
        "aFailedFirstSnapshotStillObservesLaterClusterMembership",
        "aDeadlineCheckBorrowsOnlyTheLiveOwnersSession",
        "losingTheNewRouteDoesNotDiscardTheAlreadyDuePrimaryAlarm",
        "maximumRecheckIntervalIsStillATimerUntilAnotherCallerClaimsIt",
        "timeSpentInspectingTheFallbackDoesNotRestartThePrimaryRecheckInterval",
        ("aDuePeerMayBeTriedButRetirementCannotEraseItsRestriction(boolean)", 2),
        "aFailedSwitchStillHearsTheNextOpeningOnTheFallback",
        ("selectionDoesNotCallApplicationPropertiesUnderTheSharedLoadBalancerLock(boolean)", 2),
        "selectionCanSkipAnIncidentWhileAnotherThreadInspectsTheProviderException"),
    "PooledRateOrderTest": (("delayedBorrowerCanLosePriority(Change)", 8),),
    "PoolWaitDeadlineTest": (
        ("onlyALiveRateGrantResumesBorrowing(AtGrant)", 3),
        ("elapsedDeadlineWhileWaitingToChargeTheProvider(BeforeCharge)", 3),
        ("providerCheckCanUseTheLastInstantEvenForAnIdleLease(boolean)", 2),
        "overallDeadlineDuringTheWakeEndsAcquisitionBeforeAnyRateWait"),
    "RetainedRoutePolicyTest": (
        ("anotherBorrowerWinsBetweenSelectionAndClaim(String, String)", 3),
        ("everyBypassedStageKeepsItsOwnPolicyDuringDrainAndClusterReuse(boolean, boolean)", 3),
        ("onlyCheckStagesStillBypassedAtHandoff(String, String)", 6),
        ("refusalBeforeAOrAfterB(Refusal)", 2)),
    "RetiredRouteMembershipTest": (
        "drainingADirectParticipantCannotBypassItsRefusal",
        "retirementAloneDoesNotJustifyFailoverEvenIfTheOldMemberOnceFailed",
        ("aBusyRecheckStillRequiresPermissionToBypassAnEarlierFailure(boolean)", 2)),
    # Claim release/disposal must settle even after callbacks fail or cancel.
    "LifecycleDelegatingTransportImplTest": (
        "aStopBetweenClaimAndPickupReturnsTheHealthyLeaseInsteadOfHandingItOut",
        "healthyReleaseDoesNotWaitForEventualDisposal",
        "aFailedHandoffStillInvalidatesAndAwaitsTheClaim",
        "cancellationMayCompleteDisposalBeforeTheCallerReadsTheLease",
        "failedInvalidationStillWaitsForDisposal",
        "failedReleaseWaitsForInvalidatedDisposal",
        "returningAnAlreadyInvalidatedLeaseWaitsForDisposal",
        "expiryAfterTrackingKeepsBothReturnAndDisposalFailuresOnTheTimeout",
        ("disposalFailureDoesNotReplaceReleaseFailure(boolean)", 2),
        ("disposalFailureDoesNotReplaceInvalidationFailure(boolean)", 2)),
    "PinnedConnectionAbortTest": (("acceptingTheFirstEmailDoesNotCertifyTheConnectionForTheNextBorrower(boolean)", 2),),
    "FailoverProviderContractTest": (
        ("cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover(boolean, boolean)", 4),
        "caughtCallbackSubmissionFailureDoesNotHideScopeCleanupFailure",
        ("anUnreportedProviderFailureSettlesBothViewsAndNeverReplays(boolean, boolean)", 4),
        "cancellationBeforeAnUnexpectedProviderExitStillWins",
        ("sharedDisposalKeepsSubmissionAndCallbackFailuresSeparate(boolean, boolean)", 3),
        ("aCaughtUndeclaredFailureDisqualifiesThePinnedConnection(boolean, boolean)", 3)),
    "RetryProviderBoundaryContractTest": (
        "cancellingARetainedBatchDuringBackoffMarksTheRetryWaitAsFailed",
        "waitingCapacityFailuresPreserveTruthAndReleaseTheirPermits",
        "acceptedOrRefusedSubmissionFollowedByCleanupFailureNeverReplays",
        ("aClosingRecipientReplyEndsTheRetainedSend(boolean, boolean)", 4),
        ("interruptedRetryWaitKeepsTheLastRefusalAndTheInterruption(String)", 3),
        "failedPooledReacquisitionKeepsTheRefusalOnThePoolFailure",
        ("cancellationDuringAdapterSelectionStopsBeforeTheProviderAndKeepsAnyRefusal(boolean, boolean)", 4),
        ("cancellationDuringFailedAdapterLookupUsesOnlyThisEmailsReceipt(boolean, boolean, String)", 8),
        ("anUndeclaredFailureOnRetryRetiresTheEarlierRefusalAndTheConnection(String, boolean)", 5)),
    "MailTransportAdapterResolverTest": (
        ("anUndeclaredCapabilityFailureCannotStartSubmission(String)", 4),
        "genericSubmissionPreservesAnUndeclaredCheckedCauseWithoutInventingAReceipt",
        "genericFallbackReturnsPartialRecipientFactsAndOriginalFailure",
        "exactlyOneSupportingAdapterOwnsSubmission",
        "ambiguousAdaptersFailInDeterministicClassNameOrder"),
    "ConnectionFailoverTest": (
        ("cancelledRecheckReleasesTheVisitWhileDisposalIsPending(boolean)", 2),
        ("retainedBatchKeepsItsOriginalMembersAfterChangingFallback(boolean)", 2),
        ("onlyAnOriginalPeersRefusalCanStopTheRetainedBatch(boolean)", 2),
        ("combinedSetupEvidenceRequiresBothPermissionsOnTheFirstAndCachedSend(boolean, boolean)", 4),
        ("cleanupCannotEraseAnInterruptionDuringSetup(boolean, boolean, boolean)", 6),
        ("aDepartingPeerCannotEraseTheAuthenticationFailureSeenByAnEarlierStage(boolean)", 2),
        "aLiveRefusalStillRestrictsTheSameTraversalAfterAnotherConnectionRecovers",
        "aNewRefusalAfterVisitingAMemberAppliesToTheNextSearch",
        "nestedRelationshipsKeepOneObserverAndClosingInitiatorLeavesBorrowedMailersUsable"),
    "ConnectionSetupAuthenticationFailureTest": (
        "certificateEvidenceStillControlsObservedOutages",
        "combinedSetupEvidenceKeepsBothRestrictionsWhenLaterFailuresReplaceEitherCause",
        "providerExceptionInspectionCannotEraseAnInterruption"),
    "ConnectionRecoveryOwnershipTest": (
        "onlyTheSameNamedDestinationInOneFactorySharesAnIncident",
        "aLateCallerCannotAnnounceAnotherVisitsRemedy",
        "independentFailureDoesNotSpendTheOwnersBackoffStep",
        "newConnectionInsideAnOlderOpenVisitUsesTheCurrentGenerationButRetainsItsOwnOwner",
        "abandonedHandoffIsNotRecoveryAndCannotPublishLater"),
    "AcquiredConnectionObservationTest": (
        ("eitherLeaseMayReturnFirstEvenWhenHandbackFails(boolean)", 2),
        "aFailedPickupGuardsCleanupAndLeavesTheCallerFreeToCheckAgain",
        ("cancelledHandoffDoesNotPublishRecoveryAndReleasesExactlyOnce(boolean)", 2),
        ("expiryDuringPickupReturnsAHealthyLeaseWithoutAnnouncingRecovery(boolean)", 2),
        "failedHandleReadStillSettlesTheClaimAndPreservesTheOriginalFailure",
        "healthyReusedLeasePublishesRecoveryWithoutInventingPhysicalSetup"),
    "OAuth2AccessTokenProviderTest": (
        ("providerFailureSettlesTheSendAndLeavesShutdownRunnable(boolean)", 2),
        "undeclaredProviderFailureMustReachTheMailerAsAMailFailure"),
    # Cross-owner callback guards and launch/submit/cleanup completion ownership.
    "PoolCallbackCloseTest": (
        "disposalStillRefusesDiagnosticsAfterANestedSetupFailed",
        ("diagnosticsCannotWaitOnPhysicalCallbacksBeforeOrAfterBorrowing(boolean)", 2),
        ("physicalSetupProtectsOtherTargetsButSubmissionAndCallerCanStillClose(boolean)", 2),
        "reusingAnExistingConnectionProtectsTheProviderHealthCheck",
        "twoRetiringProvidersCannotJoinEachOthersShutdown",
        "nestedSetupAndFailedPreparationRestoreEachEnclosingScope",
        "finalDisposalRejectsTheJoinButAllowsAsyncInitiationAndAlreadyCompletedClose",
        "currentDisposalCannotWaitOnASenderThatMayFailOverToTheSamePoolLater",
        "aProviderCannotStartBlockingShutdownAcrossTheTwoApis",
        "workerCreationCannotBlockOnAnotherMailersShutdown"),
    "SimpleBatchTransportSetupCleanupTest": (
        ("closesAcquiredTransportWhenLifecycleSetupFails(SetupFailure)", 2),
        ("retainsSetupFailureWhenClosingAlsoFails(CloseFailure)", 4),
        ("aBatchKeepsOneAbortForTheRetainedConnection(boolean)", 2),
        ("aPinnedCallbackBindsEachEmailAfterOpeningEnds(boolean)", 2),
        "disposalDuringPickupStillReportsCancellationAndMakesRoomForAnotherSend",
        "anAbortOnTheCancellationThreadProtectsThePoolOnlyUntilItReturns",
        "failedSharedDisposalCannotRevokeAnAcceptedEmail",
        "aPinnedPooledSendProtectsItsOwnAbortAfterTheOpeningControlRetires",
        "keepsAbortRegisteredWhileTransportCloseIsRunning"),
    "BatchTransportExecutorShutdownTest": (
        ("escalationDiscardsEveryLeaseBeforeTheCallbacksReturn(boolean)", 2),
        ("returningOneCallbackKeepsItsSiblingAccepted(int, Escalation)", 6),
        "forceDuringFinalDisposalJoinsCleanupWithoutStoppingWorkersAgain",
        "forceStillInterruptsAnInlineContinuationAfterTheOperationResultIsAvailable",
        "interruptedCloseLeavesTheGracefulShutdownForAnotherCaller",
        "forcedShutdownDuringConnectionSetupRejectsTheLateLease",
        "theLauncherCanObserveShutdownButCannotWaitForItsOwnWorker",
        "publicationCannotWaitForCleanupThatNeedsItsRegistrationMonitor",
        ("providerCloseCannotStartAnotherFacadeShutdownEvenDuringForce(boolean)", 2),
        ("handoffCannotWaitForTheWorkItHasYetToSubmit(boolean)", 2),
        "executorCanCloseAfterItsInlineOperationHasLeft",
        "executorThrowingAfterPickupCannotReplaceTheCallbackResult",
        "closingDuringProviderInspectionRefusesTheUnpublishedRegistration",
        "unrelatedSendsAndShutdownCanFinishWhileProviderInspectionIsPaused",
        ("failedWorkerStartFailsEveryCurrentViewAndALaterCallCanFinishCleanup(boolean)", 2),
        "anEscalationInProgressKeepsCleanupFromFinishingEvenIfTheWorkerIsRetried",
        "aShutdownEffectErrorSettlesTheFutureAndStillClosesThePool",
        "callerMutationCannotChangeAnotherShutdownViewOrReleaseBlockingClose",
        "forcedShutdownEscalatesGracefulShutdownAndPreservesBorrowedExecutorOwnership",
        "synchronousExactSessionCallbackCannotCloseItsOwnerAndContextIsRestored",
        ("submittedCallbackCannotCloseItsOwner(ExecutionMode)", 3),
        ("inlineCompletionCannotCloseItsOwner(boolean)", 2),
        "inlineForcedCancellationCannotCloseBeforeCleanupCanStart",
        "nestedFacadesRetainEveryOwnerAndRestoreOuterContextAfterFailure",
        "nestedOperationsOfSameFacadeRetainOuterOwnerAfterInnerFailure",
        ("callbacksMayInitiateNonblockingShutdown(boolean)", 2),
        "directExecutorRestoresContextBeforeAlreadyCompletedFutureContinuation",
        "rejectedSchedulingRestoresContextAndPreservesOriginalCause"),
    # Reporting is not a producer of send completion or shutdown completion.
    "MailSendProgressDispatcherTest": (
        ("inlineObserverInterruptDoesNotStopDispatching(boolean)", 2),
        "interruptedExecutorRejectionDoesNotStopTheOwnedDispatcher",
        "coalescesPerIdAndNeverHandsOffASecondCallbackWhileOneIsOutstanding",
        "blockingCallerRunsExecutorNeverRunsOnThePublishingThreadAndShutdownDoesNotInterruptIt",
        "closingDiscardsPendingAndAlreadyHandedOffButUnstartedCallbacks",
        "completedAndRejectedTasksReleaseTheirOwnerAndSnapshotEvenIfTheExecutorRetainsThem",
        "executorStartingThenThrowingDoesNotReleaseTheRunningCallbackSlot",
        "callbacksCanPublishMoreProgressWithoutReentrantDispatch"),
    "MailSendProgressSmtpTest": (
        "interruptingTheOwnedProgressThreadInOneSendStillReportsTheNextSend",
        "closingTheMailerDiscardsUnstartedReportingAndDoesNotOwnTheApplicationExecutor",
        "progressCallbackCanCloseItsMailerAfterSendingHasStarted",
        "resultCanArriveBeforeLateProgressAndReportingDoesNotOwnCompletion",
        "blockedProgressCanCloseItsMailerWithoutDeadlockingSendCompletion"),
    # Admission and retained identities under real reply and ledger pressure.
    "DaemonExecutionAdmissionTest": (
        "aFifthCommandCanQueueWhileAllFourApplicationWorkersAreBusy",
        "duplicateAndChangedPayloadKeepOneExecutionAfterTheOriginalClientDisconnects",
        "unexpectedReplyEnqueueRejectionRetiresOnlyNewOwnersAndReturnsEveryReservation",
        "stopRefusesQueuedNewOwnersWithoutPoisoningQueuedOrCapacityRefusedDuplicates",
        "simultaneousStopAndAuthenticatedHandoffsKeepOneTerminalResultPerIdentity",
        "queuedDuplicateRetainsItsCapturedResultAcrossLedgerOutputPressure",
        "shutdownFencesAnIncompleteResultEvenWhenTheApplicationExecutorTerminates",
        "futureFreshAuthenticatedFrameCannotExecuteAgainAfterAgedLedgerPressure",
        "failedAuthenticationSessionAndFreshnessNeverReachApplicationAdmission"),
    "RequestLedgerTest": (
        "capacitySkipsAPendingRequestToEvictAnEligibleResult",
        "outputPressureAtZeroRetainsTheIdentityAndTheEarlierObserversResult",
        "aPendingRequestOutlivesTheRetentionWindowAndDrainKeepsItsOwnResult",
        "publicationCannotExpireBeforeTheLedgerAccountsForIt",
        "duplicateUuidAttachesToOneResultAndChangedContentIsRejected",
        "duplicateContentIncludesWorkingDirectoryAndArgumentBoundariesButIgnoresTimestamp",
        "capacityEvictionCoversBothSidesOfTheAcceptedTimestampWindow",
        "ordinaryExpiryStillReleasesCompletedIdentityAndOutputAfterFiveMinutes"),
    "DaemonControlSaturationProcessTest": (
        "statusAndStopRemainResponsiveWithEightSlowSmtpCommands",
        ("fullExecutionReplyCapacityRejectsOverflowAndStopRefusesUnadmittedCommands(boolean)", 2)),
    # Closing follows the entry removed from lookup even when its replacement is ready.
    "DaemonMailerRegistryTest": (
        "idleSweepStartsAtPublicationAndRestartsWhenTheLastLeaseReturns",
        ("capacityComparesTimeSincePublicationWithTimeSinceRelease(boolean, boolean)", 4),
        "idleSweepRechecksAgeAfterTheLastLeaseReturns",
        "capacityScanSeesTheReleaseBeforeComparingIdleAges",
        "capacityEvictsTheOldestIdleMailerAcrossClockRollover",
        "idleSweepMeasuresTheTimeSinceReleaseAtTheLowerClockLimit",
        "synchronousShutdownKeepsItsLeaseGraceAcrossClockRollover",
        "constructionThatFinishesAfterShutdownIsRetiredAndCannotPublish",
        "concurrentFirstUsePublishesExactlyOneMailer",
        "capacityEvictsOnlyIdleProfilesAndRejectsWhenEveryEntryIsActive",
        "idleSweepRetiresOnlyExpiredUnleasedMailers",
        "zeroIdleTimeoutDisablesTheIdleSweep",
        "postDrainShutdownForceRetiresAStillLeasedMailerAndRejectsNewWork"),
    "DaemonExistingMailerLeaseTest": (
        "repeatedReleaseCannotRetireAnotherLease",
        "missingProfilesDoNotCreateOrEvictSendingEntries",
        "pendingConstructionIsAMissWithoutWaitingForItsFactory",
        "anExistingLeaseProtectsItsMailerFromCapacityRetirement",
        "failedAndClosedEntriesCannotSupplyAnExistingLease"),
    "DaemonMailerRegistryEvictionTest": (
        "capacityPrefersTheMailerAlreadyIdleWhenTheScanStarted",
        "failedFactoryReturnsCapacityAfterCandidateEnumeration",
        "newlyLeasedOldestCandidateDoesNotHideAnotherIdleMailer"),
    "DaemonMailerRegistryShutdownTest": (
        "interruptedIdleCloseRemainsOwnedUntilTheActualCleanupCompletes",
        "everyFrozenEntryCanStartClosingEvenWhenMoreThanFourClosesBlock",
        "pendingConstructionAlreadyOwnsItsCloseBarrierWhenShutdownStarts",
        "capacityRetirementRemovedFromLookupStillParticipatesInShutdown",
        "closeFailureRemainsObservableWhileOtherMailersStillClose"),
    # The first stop fixes both budgets. Only the standalone process may enforce termination.
    "DaemonShutdownTest": (
        "applicationGraceAndTotalDeadlineSurviveClockRollover",
        "productionBudgetsKeepThirtySecondsGraceWithinSixtySecondsTotal",
        "firstStopOwnsBothBudgetsAndDuplicateStopsCannotResetTheWatchdog",
        "authenticatedStopKeepsTheWatchdogThroughLaterJvmShutdown",
        "authenticatedStopAfterAccountingOnlyCleanupReusesItsRemainingBudget",
        "embeddedShutdownHasNoProcessTerminationAuthority",
        "jvmShutdownKeepsTheSignalOwnedExitInsteadOfHaltingWithSuccess",
        "dedicatedWatchdogDoesNotNeedTheCommandOrCleanupWorkerToReturn",
        "invalidTimingSeamsCannotExtendGracePastTheWholeBudget",
        "startupFailureCleanupDoesNotAcquireAuthenticatedStopAuthority",
        "aBlockedStopInitiatorCannotExtendTheJvmHooksTimedWait"),
    "DaemonShutdownNetworkTest": (
        "applicationDrainInterruptsAtGraceWhileNetworkTimeRemains",
        "pendingMailerCloseAloneRetainsInstanceAfterDeadline",
        "intakeKeepsItsRemainingBudget",
        "executionRepliesKeepTheirRemainingBudget"),
    "DaemonBoundedShutdownProcessTest": (
        "stalledSmtpDoesNotOutliveProductionStopDeadline",
        ("heldSmtpExitsWithoutReleaseAndTheSameInstanceCanRecover(boolean)", 2),
        "uncooperativeCommandsRetainUncertainResultsUntilProcessExit",
        "blockedMailerCleanupCannotExtendTheProcessBudget",
        "watchdogStaysArmedAfterServerCleanupWhenAnotherJvmHookBlocks",
        "aLaterJvmShutdownCannotCancelAnAlreadyAcceptedStopsWatchdog",
        "authenticatedStopOnAnAcceptedChannelStillBoundsFailedRuntimeCleanup",
        "invalidStopDuringFailedRuntimeCleanupCannotGrantHaltAuthority",
        "embeddedExecutionRetainsTheInstanceLockInsteadOfHaltingItsJvm",
        "disconnectAndDuplicateStopCannotRestartTheBudget",
        "aCommandFinishingDuringGraceKeepsItsSuccessfulResult",
        "refusedDuplicateStartupCannotArmASuccessfulStopWatchdog",
        "failedStartupCannotArmASuccessfulStopWatchdog",
        "signalShutdownKeepsItsConventionalExitStatus",
        "restartWaitsForTheHeldDaemonToExitBeforePublishingItsReplacement"),
    "DaemonShutdownRelayTest": (
        "stopDrainsBothProbesWaitingOnOneCachedMailer",
        "lostReplyAndDuplicateStillSubmitOnce",
        "temporaryRefusalRetriesWithinOneCommand"),
}

# The Unix socket and SIGTERM witnesses must still be selected. A runtime
# fallback can excuse these specific cases, never the forced TCP variant.
TCP_FALLBACK = "The local runtime selected its supported TCP fallback instead of Unix-domain sockets"
PROCESS_ASSUMPTIONS = {
    ("DaemonControlSaturationProcessTest", "statusAndStopRemainResponsiveWithEightSlowSmtpCommands"): TCP_FALLBACK,
    ("DaemonControlSaturationProcessTest",
     "fullExecutionReplyCapacityRejectsOverflowAndStopRefusesUnadmittedCommands(boolean)[2]"): TCP_FALLBACK,
    ("DaemonBoundedShutdownProcessTest", "uncooperativeCommandsRetainUncertainResultsUntilProcessExit"):
        "The runtime selected its supported TCP fallback",
    ("DaemonBoundedShutdownProcessTest", "signalShutdownKeepsItsConventionalExitStatus"):
        "Process.destroy does not deliver Unix SIGTERM on Windows",
}


def qualified_class(suite):
    package = next((name for name, suites in PACKAGES.items() if suite in suites),
                   "org.simplejavamail.mailer.internal")
    return package + "." + suite


def required_cases(suite):
    names = set()
    for item in METHODS.get(suite, ()):
        if isinstance(item, str):
            names.add(item)
        else:
            method, count = item
            names.update(f"{method}[{index}]" for index in range(1, count + 1))
    names.update(f"{method}[{index}]" for method in PROBE_HANDOFF.get(suite, ()) for index in (1, 2))
    return names
