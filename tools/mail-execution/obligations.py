"""Minimum checks for caller promises. Keep these independent of fault configurations and generated histories."""
from typing import NamedTuple

from check import CHECKS, EXPECTED, ROOT
from execution_trace import require
from expected_profiles import ORDINARY
from scenarios import cases
from tlc_profiles import parse_profiles
from wait_contracts import TEST_MODULES


class Promise(NamedTuple):
    decision: str
    model: str
    profiles: str
    invariants: str
    properties: str
    suite: str
    example: str = ""


# One representative Java check per rule group. The wait inventory checks the individual
# handoffs. A finite example cannot prove the progress properties listed alongside it.
PROMISES = (
    Promise("0019 request ownership", "DaemonAdmission", "Progress Spare",
            "OriginalOnly AcceptedSurvives Accounting Disposition ClosedDisposition ControlAvailable AdmissionAvailable",
            "RepliesDrain ObserverReadOnly Registration AvailableWork", "DaemonExecutionAdmissionTest", "daemon-admission-shared"),
    Promise("0019 retained output", "DaemonAdmission", "Progress Spare",
            "CapturedOutput",
            "Registration", "RequestLedgerTest", "daemon-admission-evicted"),
    Promise("0019 Mailer capacity", "DaemonMailerRegistry", "Progress Held",
            "UniqueFactory Capacity EntryIdentity LeaseAvailable SweepAvailable",
            "CapacityDecision", "DaemonMailerRegistryTest", "registry-capacity"),
    Promise("0019 interrupted cleanup", "DaemonMailerRegistry", "Progress Held",
            "FrozenOwnership StableJoin",
            "InterruptedWait", "DaemonMailerRegistryShutdownTest", "registry-interrupted"),
    Promise("0019 ordinary retirement", "DaemonMailerRegistry", "Progress",
            "",
            "EligibleRetirement EligibleBorrow ContinuedSearch Drained", "DaemonMailerRegistryEvictionTest"),
    Promise("0019 independent retirement", "DaemonMailerRegistry", "Held",
            "",
            "Independent", "DaemonMailerRegistryShutdownTest", "registry-blocked"),
    Promise("0019 stop budget", "DaemonShutdown", "Progress",
            "OriginalDeadline NetworkBudget ExitAuthority ControlIndependent DrainAvailable",
            "Progress", "DaemonShutdownTest", "daemon-shutdown-repeat"),
    Promise("0019 shutdown result", "DaemonShutdown", "Progress",
            "SingleCommand AcceptedWork CloseRetained LockRetained ObserverAvailable",
            "ResultStable Publication", "DaemonShutdownReplayTest", "daemon-shutdown-ambiguous"),

    Promise("0045 one place", "Dispatch", "Safety",
            "NoOverlap",
            "", "CapacityDispatchTest", "publication-fifo-close"),
    Promise("0045 FIFO turns", "Dispatch", "Progress",
            "",
            "BothAdmitted", "DispatchProgressTest"),
    Promise("0045 rotate offers", "Dispatch", "Rotation",
            "",
            "Turn", "CapacityListenerModelTest"),
    Promise("0045 demand and earlier offers", "Dispatch", "Parallel",
            "Bounded NoLateEntry WakeRestoresDemand",
            "NoLostWake RejectionWaitsForSignal FailureNeedsPool EmptyNeedsWake ResumeRechecks CurrentEmptyParks WithdrawnStaysOut", "CapacityListenerModelTest", "callbacks-late-rejection"),
    Promise("0045 sibling withdrawal", "Dispatch", "Parallel",
            "Bounded NoLateEntry",
            "CurrentEmptyParks WithdrawnStaysOut", "CapacityDispatchTest", "publication-pause"),
    Promise("0045 shared refresh", "ListenerAlarm", "Due Later",
            "PreserveDeadline WaitingListenerNotified",
            "DueRefresh", "ListenerProgressTest", "listener-due-resume"),
    Promise("0045 empty queue", "ListenerAlarm", "Empty",
            "EmptyStaysAsleep PreserveDeadline",
            "DueRefresh", "ListenerProgressTest", "listener-due-timer"),
    Promise("0045 listener retirement", "ListenerRotation", "Paused Active",
            "SameSources",
            "EachOffered", "ListenerProgressTest", "listener-retire-active"),
    Promise("0045 paused source", "ListenerRotation", "Paused",
            "SkipPaused",
            "", "ListenerProgressTest", "listener-retire-paused"),
    Promise("0045 independent outbox", "MixedListeners", "Stalled Full",
            "OnePlace",
            "BulkProgress", "PublishedPoolRoomTest"),
    Promise("0047 final route check", "MixedListeners", "Safety Full",
            "OnePlace Authorized EligibleOffer",
            "", "PublishedPoolRoomTest", "listener-mixed-restrict"),
    Promise("0045 supported entry", "PoolCheck", "Safety",
            "GrantOwnership InspectionInputs",
            "EnterWithValidPlace ValidEntry ExpiryParksWithoutWake WakeSurvivesExpiry FullRetainsDemand SuccessorKeepsPlace", "CapacityDispatchTest", "pool-wake-room"),
    Promise("0045 unread outbox", "PoolCheck", "Safety",
            "InspectionInputs",
            "RefreshAfterChange FailedCheckNeedsSignal", "CapacityListenerModelTest", "pool-wake-failure"),
    Promise("0047 inspection ownership", "Inspection", "Safety",
            "OneInspector WakeStillOwned",
            "EventuallyOffered WakeQueuesSource OfferOnVisit", "CapacityDispatchTest", "inspection-during"),
    Promise("0045 watch delivery", "WatchLifetime", "Safety",
            "SubscriptionsLive AnswerEnabled",
            "NoRetiredReply WatchDelivery", "PublishedPoolRoomTest", "watch-replacement"),
    Promise("0047 returned place", "DispatchAdmissionJoin", "Progress",
            "NoOverlap",
            "BothOffered BothAdmitted OfferNamesListener", "DispatchProgressTest", "join-dispatch-opening"),
    Promise("0030 retry authority", "SendRetry", "Safety",
            "CannotWaitOnSelf StopAndReceipt TurnOwnership AcceptedOutcome ResumeWinner",
            "SubmissionSafety RetryDecision StaleReplyIsHarmless", "MailSendRetrySchedulingTest", "retry-guard-middle"),
    Promise("0047 retry startup", "SendRetry", "Safety",
            "WorkerHeldThroughCompletion SingleDecision ReservedThroughExit StartupOwnership StartupResult OneCleanupPerEntry",
            "InitialStopWaits InitialReplyIsHarmless StrandedExitFirst ExitOwnerStable ClaimStaysFinal ReportRequired ReportRelease",
            "MailSendRetryHandoffTest", "execution-retry-reported"),
    Promise("0047 turn retirement", "SendRetry", "Progress",
            "", "EventuallyDone", "MailSendRetryHandoffTest", "execution-retry"),
    Promise("0030 waiting capacity", "RetryPermits", "Safety",
            "Balanced SameReady", "TicketTransfer ReadyProgress", "MailSendRetrySchedulingTest", "permits-early"),
    Promise("0030 obsolete replies", "RetryTurns", "Safety",
            "ObsoleteAlarm ObsoleteTask", "ObsoleteReply", "MailSendRetrySchedulingTest", "retry-late-alarm"),
    Promise("0016 returning retry", "RetryWorkerJoin", "Safety",
            "Safe RetryPlace", "SubmissionSafety ReturnsBoth", "MailSendRetryHandoffTest", "join-retry-race"),
    Promise("0030 stopped ticket", "RetryStopJoin", "Progress",
            "StillReportable StoppedOnce SingleDecision WithdrawalFirst", "Drained LateAlarmHarmless",
            "MailSendRetrySchedulingTest", "stop-alarm-failed"),

    Promise("0029 selection", "Routing", "Safety",
            "ChoosesAvailablePeer FiniteMembership OnlyOutagesAdvance RefusalPreserved PinnedSubmission CanConnect StoppedOutcome",
            "MembershipStaysFrozen PinnedVisit SelectionDecisions SetupEvidence SetupAfterStop LiveConnection ReplyPreserved",
            "ConnectionFailoverTest", "route-strict-inspect"),
    Promise("0047 selection", "Routing", "Progress", "", "EventuallyDecided EventuallySelected",
            "PoolCapacityWatchTest", "route-busy-during"),
    Promise("0029 incident", "Incident", "Safety",
            "NoBypass PermitAuthorized CleanRecovery KindsRetained ReadyAfterRecovery", "",
            "ConnectionFailoverTest", "incident-auth-cert"),
    Promise("0029 acquisition", "Recovery", "Safety", "ExclusiveRecheck WaitForDisposal",
            "OlderCannotOverrule RightToRecheck CurrentSuccess Settlement",
            "AcquiredConnectionObservationTest", "recovery-setup-cancel"),
    Promise("0029 recheck", "RecheckVisit", "Safety", "SingleBackoff LocalCancellation ReplacementOwns",
            "VisitAndGeneration", "ConnectionRecoveryOwnershipTest", "visit-replacement"),
    Promise("0045 selector", "SelectorRecoveryJoin", "Safety", "Safe WakeSurvives WithdrawalWakes BothRetired",
            "RestoresRoom", "SelectorRecoveryJoinTest", "join-selector-withdrawal"),

    Promise("0011 latest provider call", "ProviderEvidence", "Safety",
            "FreshEntry OwnReceipt RetryOnlyRefusal",
            "AcceptanceSurvives CleanupStopsReplay LookupPreserves CountEntry ReplyRecorded ReleaseDecision EvidenceSettles",
            "RetryProviderBoundaryContractTest", "provider-retry-foreign"),
    Promise("0030 cleanup before replay", "AttemptCleanup", "Safety",
            "BothReleases HistoryIndependent RefusalPrimary ReplayAuthorized",
            "ResourceFailuresKept PreserveReply CleanupSettles",
            "MailSendCleanupControlTest", "history-refuse-fail-close"),
    Promise("0015 next borrower", "LeaseHealth", "Safety",
            "NeverRehabilitate PreserveReuse",
            "BorrowerServed",
            "LeaseHealthTest", "lease-provider-success"),
    Promise("0012 terminal publication", "TerminalPublication", "Safety",
            "FreshEntry KnownResult OwnReceipt RetryOnlyRefusal OnePublication",
            "EventuallyReported DecisionFinal",
            "ReportingFailureTest", "terminal-cleanup"),
    Promise("0011 prior receipt at publication", "TerminalPublication", "Safety",
            "", "LookupKeepsEvidence", "CheckedProviderExitTest", "terminal-lookup"),

    Promise("0045 grant and drain", "Admission", "Safety",
            "Conservation Fifo RetirementReturnsGrants RetryEligible ReportAvailable", "AdmissionEffects",
            "MailSendAdmissionTest", "listener-transfer"),
    Promise("0047 FIFO progress", "Admission", "Progress",
            "", "EventuallyRetired WaitingEnds",
            "MailSendAdmissionTest", "fifo-live"),
    Promise("0045 spare opening", "AdmissionHandoff", "Safety Spare",
            "Conservation Fifo NoHiddenOpening RespectWaiters SparePublished OneOfferPerPlace", "",
            "CapacityDispatchTest", "spare-opening"),
    Promise("0045 alarm", "AlarmInstallation", "Safety",
            "Conservation", "AlarmRejection AlarmOwnership",
            "MailSendAdmissionTest", "alarm-installed-late"),
    Promise("0045 expiry boundary", "ReservationExpiry", "Safety Callback",
            "Conservation SuccessorOwnsPlace LiveGrantUsable", "ExpiryWins NoLateEntry TimeLimitsConsumption TimeLimitsEntry ReservationDecision",
            "MailSendAdmissionTest", "expiry-spent"),
    Promise("0016 worker startup", "WorkerReplacement", "Safety Direct",
            "NoStrandedTurn PreserveSubmission SoleOwner", "WorkerEffects",
            "BufferedWorkerStartupTest", "replacement-declined"),
    Promise("0016 worker replacement", "WorkerReplacement", "Safety",
            "ReplacementAvailable", "",
            "MailSendExecutorTest", "replacement-retry-drain"),
    Promise("0047 worker progress", "WorkerReplacement", "Progress",
            "", "EventuallySettled",
            "MailSendExecutorTest", "replacement-replaced"),

    Promise("0047 worker lifetime", "ExecutionDependencies",
            "Self Independent Accepted BorrowedAsync RetryAsync Guarded Overlap Idle Worker Operation WorkerAsync",
            "Safe CorrectLifetime CloseMeansDrained WorkerTerminated ProperRefusal DrainedBeforeTermination",
            "CloseDecision ObserverReturns EachSendFinishes CloseSettles",
            "BorrowedExecutorCloseTest", "close-borrowed"),
    Promise("0047 competing waits", "SharedClose",
            "Same Siblings Sync Interrupted Withdraw Race Draining Callbacks",
            "NoLostPermit",
            "Settles NoUnnecessaryRefusal WorkerOutcome AdmissionOrder",
            "BorrowedExecutorCloseTest", "close-shared-siblings"),
    Promise("0047 dependent callers", "WorkerWaitGraph", "Progress",
            "Recorded",
            "EachReturns Refusal",
            "BorrowedExecutorCloseTest"),
    Promise("0016 shutdown attempt", "MailerShutdown", "Progress",
            "AdmissionSealed OneCleanup LaunchSettled MetadataKept BeforeRetirement ReentryAnswer",
            "ShutdownFinishes ViewIdentity",
            "MailerShutdownContractTest"),
    Promise("0017 deferred cancellation", "ReporterHandoff", "Progress",
            "ReportHeld OneReporter OriginalResults Inert", "ReporterPickup LaunchDecision RetryOnce CompletionOrder", "ReporterStartupTest"),
    Promise("0016 completion drain", "ReporterHandoff", "Progress",
            "StartupHeld CompleteDrain", "Settled", "ReporterStartupTest"),
    Promise("0016 operation entry", "OperationEntry", "Progress",
            "ReadLifetime DrainWaits AdmittedWork", "FixedInputs AccessOwned SelfCloseDecision ScopeReturn Settled",
            "MailerShutdownContractTest"),
    Promise("0029 peer settings", "OperationEntry", "Progress",
            "NoReplacementRead NoDeniedWork Outcome", "FixedInputs ScopeDecision AccessOwned ScopeReturn Settled",
            "MailerSessionOwnershipTest"),
    Promise("0039 Session ownership", "SessionClaim", "Progress",
            "Protected Exclusive ClaimScope",
            "Finishes FirstClaim",
            "MailerSessionOwnershipTest"),
    Promise("0047 registry callbacks", "RegistryJoin", "Progress",
            "OnlyIndependent Membership CurrentAdmission",
            "RegistrySettles",
            "PoolRegistryReentryTest"),
    Promise("0015 claim handback", "ClaimSetup", "Safe",
            "StopHonored SettledOnce",
            "RoomBeforePickup AvailableAgain ClaimOwnership",
            "ClaimObservationOwnershipTest"),
    Promise("0017 lease pickup", "LeasePickup", "Safe",
            "HeldUntilReturned AcceptedOnce NeverBorrowAborted NoNeedlessDiscard EarlyStop DisposalSettled SubmissionCount",
            "AcceptanceSurvives NoLoss DispositionObserved",
            "LifecycleDelegatingTransportImplTest"),
    Promise("0016 pool callbacks", "PoolCallbackJoin",
            "Protected Draining Reciprocal Finished Independent Async Publication PublicationAsync",
            "PoolSafe WorkerTerminated NoSpuriousRefusal ReverseContract CallerHasReturned",
            "RequestContract Settled RefusalKeepsEntry ReverseWait WorkBeforeShutdown",
            "PoolCallbackCloseTest"),
    Promise("0048 relay verdict", "PinRoute", "Progress",
            "Preflight OriginalEvidence Returned KeyPermission Available Answered DecisionMatches PolicySelection ReceivedVerdict", "KeepVerdict Terminates", "PinRouteTest", "pin-route-strict"),
    Promise("0015 background demand", "CoreDemand", "Progress",
            "ReservationReturned CallbackReturned",
            "OnlyNeeded AskWhenNeeded AskBeforeCommit RoomRemains FirstPermission FinalPermission ReserveWhenNeeded PublishWhenAllowed PreserveClaim ForegroundPublication FinalEntry Retires", "CoreDemandTest", "core-demand-close"),
    Promise("0039 whole-route activation", "RouteActivation", "Progress",
            "PreparedBeforeRegistration RetireBeforeRelease Exclusive FailedRestoration RetireBeforeRestore BuiltRoute",
            "Completes", "SessionApplicationContractTest"),
    Promise("0015 initializer ownership", "PoolRegistration", "Safe",
            "OneInitializer OnlyCurrent OpeningDelivered OnlyCurrentReady CurrentSubscription CurrentPublication",
            "ReplacementSurvives Settles",
            "BatchTransportSelectionTest"),
    Promise("0015 physical retirement", "PoolRetirement", "Progress",
            "StartupGate ViewResult WorkerPair OwnsWork TracksRegistration",
            "RetirementFinishes CancelledStable DisposalAck RetiringOwner",
            "BatchTransportExecutorShutdownTest"),
    Promise("0016 standalone cleanup", "BatchCleanupLaunch", "Progress",
            "Producer Sealed LauncherFree ViewLifetime ForceSettled",
            "Recovered ForceDecision LeaseDisposition CallbackLifetime",
            "BatchTransportExecutorShutdownTest"),
    Promise("0016 pickup", "ProbeStartup", "Progress",
            "PickupFinal RejectionPublished NoDiscardedEffects OnlyAfterWorker",
            "TerminalStable SettledStartup PublishedOnce ClaimPreserved WorkerStep HealthyToken",
            "MailerPickupContractTest", "probe-rejected"),
    Promise("0043 proxy steps", "ProbeSetup", "Progress",
            "NoNewRequest Remembered HealthyRequest WaitForPeer PeerDecision",
            "FirstRequest KeepDecision StopReason Settled", "ProbeProxyInterruptionTest"),
    Promise("0020 setup outcome", "ProbeSetup", "Progress",
            "ProbeFinished Attribution", "", "ProbeReplyBoundaryTest"),
    Promise("0021 trust handoff", "ProbeSetup", "Progress",
            "DisposalAttempt ReleaseEvidence", "FixedOwner", "AngusSslSocketFactoryTest"),
    Promise("0020 setup", "ProbeStartup", "Progress",
            "NoLateCredentials NoLateConnect NoLateCommand StopBeforePeer PeerEligible SetupContinues NoEarlyPeer ConnectedCommand SuppliedToken",
            "LocalProgress CleanupBeforeDecision NoSetupEscape HealthyConnect", "ProbeSessionTest", "probe-session"),
    Promise("0020 preparation", "ProbeStartup", "Progress",
            "LocalStop RestoredOnExit", "NoInvalidIO", "ProbeSettingsTest", "probe-prepared"),
    Promise("0020 capture", "ProbeCapture", "Progress",
            "NoCycle NoReentry ReaderReleased ReaderProtected", "Completes", "ProbeCaptureReplayTest", "probe-nested-capture"),
    Promise("0016 borrowing", "PooledDiagnostic", "Progress Competing Direct Room Worker Switch Reserved Allocator",
            "NoNestedWait NoStaleRefusal", "BorrowerReturns ChecksFinish RefusalPreservesOwner",
            "PooledDiagnosticTest", "diagnostic-busy-turn"),
    Promise("0047 allocation", "PooledDiagnostic", "Reserved Allocator",
            "Ownership", "", "PoolCallbackCloseTest", "diagnostic-spare-place"),
    Promise("0020 entry", "ProbeHandoff", "Progress",
            "NoInterruptedProbe NoRetiredProbe InspectionRetained ClosedBeforeReturn", "SettledProbe",
            "DeliveryRouteInspectionTest", "probe-admission-retired"),
    Promise("0020 next route", "ProbeHandoff", "Progress",
            "EveryFinding NoRetiredPeer AllSucceeded EligiblePeer NoLatePeer", "",
            "ProbeSessionTest", "probe-close-stage"),
    Promise("0020 return", "ProbeHandoff", "Progress",
            "ReplyPreserved NormalResult StopPreserved DestinationPending WaitForRelease InterruptEvidence RestoredOnExit", "",
            "ProbeInterruptionContractTest", "probe-finish"),
    Promise("0045 recurring offers", "MixedListeners", "Progress",
            "OnePlace Authorized EligibleOffer SiblingKeepsTurn", "OrderProgress BulkProgress KeepOpening",
            "MixedListenerProgressTest", "listener-mixed-return"),
    Promise("0029 retained choice", "RetainedScope", "Safety",
            "CallbackStaysPinned ReplacementReleased OriginalMembership OnlyUntouched RecheckGuarded DrainingKeepsAdmission ClusterChoice",
            "RetainedContinuation", "RetainedScopeTest", "retained-permission"),
    Promise("0047 switch", "BatchSwitch", "Safety",
            "AfterRetirement CleanupReply NoReadAfterStop ReleaseBoth KeepMiddle FenceBorrower", "Settles StopBeforeRead", "BatchSwitchTest", "switch-drain"),
    Promise("0030 retained retry", "BatchRetryJoin", "Safety",
            "Safe MiddleGuard RetainedOwners", "Drains", "BatchRetryJoinTest", "join-batch-observer"),
    Promise("0047 sustained room", "RatePoolJoin", "Progress",
            "TurnKept NoStrandedPeer", "Drains RateGrants StoppedStaysOut", "PoolAllowanceProgressTest", "rate-pool-delayed"),
    Promise("0027 attempt charges", "RatePoolJoin", "Progress", "TurnKept", "RateGrants", "MailerSendingLimitsTest"),
    Promise("0030 ordinary retry", "RetryPoolJoin", "Progress Success",
            "RetrySafe Drained", "RetryFinishes WorkerBeforeBorrow RetryRateGrants", "PoolAllowanceProgressTest"),
    Promise("0015 borrowing time", "PoolTime", "Bounded",
            "TimeKept LiveBorrow LiveReentry Immediate ExpiryReason CanGrant CanAccept",
            "StartWithTime RejoinWithTime GrantWithTime ReturnLate", "PoolWaitDeadlineTest", "pool-time-after-grant"),
    Promise("0029 retained claim", "RetainedPoolJoin", "Progress",
            "NoReadAfterStop ReleasedOnce PrefixChecked RemainderSent ClaimAvailable NoLateAcceptance RetainedCancellation",
            "BothFinish StopBeforeRead", "RetainedPoolJoinTest", "retained-pool-race"),
)


POOL_MODES = {"Progress": "own", "Competing": "busy", "Direct": "dedicated", "Room": "spare",
              "Worker": "independent", "Switch": "overlap", "Reserved": "reserved", "Allocator": "allocator"}

POOL_CONTROLS = {
    "OwnWait": ("own", "skip"), "BusyTurn": ("busy", "skip"), "Spare": ("spare", "onlyFull"),
    "Dedicated": ("dedicated", "all"), "Independent": ("independent", "global"),
    "Released": ("own", "sticky"), "Overlap": ("overlap", "boolean"),
    "ReserveWait": ("reserved", "leaseOnly"), "AllocatorWait": ("allocator", "leaseOnly"),
    "LostLease": ("own", "loseLease"), "Drain": ("own", "drain"),
}
DIAGNOSTICS = {"RouteActivation", "CoreDemand", "PinRoute", "ProbeSetup", "ProbeStartup", "ProbeHandoff", "ProbeCapture", "PooledDiagnostic"}

# Most fault names are the profile suffix with a lower-case initial. Review the
# exceptions explicitly. Two controls can fail the same rule for different reasons.
FAULTS = {
    "ProbeStartup-Inline": "overwrite", "ProbeStartup-Rejected": "late", "ProbeStartup-Token": "forget",
    "ProbeStartup-Invalid": "draft", "ProbeStartup-Prepared": "metadata", "ProbeStartup-Premature": "defer",
    "ProbeHandoff-Retired": "stale", "ProbeHandoff-AdmissionInterrupt": "missInterrupt",
    "ProbeHandoff-AdmissionRetired": "missRetirement", "ProbeHandoff-Drain": "dropOwner",
    "ProbeHandoff-Late": "receiving", "ProbeHandoff-Reset": "resetting", "ProbeHandoff-Close": "closing",
    "ProbeHandoff-Return": "returning", "ProbeHandoff-Finish": "finishing", "ProbeHandoff-LostReply": "loseReply",
}
CAPTURE_FAULTS = {"InsideGap": "gap", "InnerExit": "inner", "Sticky": "sticky"}
WITNESS_LIMITS = {"ProbeCapture-NestedReach": {"AfterCopy"}, "ProbeCapture-OverlapReach": {"Overlap"}}
CONTROL_PROPERTIES = {
    "OnlyNeeded", "AskWhenNeeded", "AskBeforeCommit",
    "RoomRemains", "FirstPermission", "FinalPermission", "ReserveWhenNeeded", "PublishWhenAllowed",
    "NoReplenishment", "PreserveClaim", "ForegroundPublication", "FinalEntry", "KeepVerdict", "NoClaimReturn",
    "NoReplacement", "NoHeldReentry", "CleanupBeforeDecision", "NoSetupEscape", "NoInvalidIO", "NoLatePickupConnect",
    "NoLocalTokenRequest", "ClaimPreserved", "TerminalStable", "PublishedOnce", "HealthyConnect", "NoRejectedSupply",
    "BorrowerReturns", "RefusalPreservesOwner",
}
WITNESS_INVARIANTS = {
    "ProbeCapture-OverlapReach": "NoReentry",
    "ProbeHandoff-AdmittedReach": "NoRetiredProbe InspectionRetained ReplyPreserved NormalResult WaitForRelease",
    "ProbeHandoff-DrainReach": "InspectionRetained StopPreserved ReplyPreserved NormalResult",
    "ProbeHandoff-InitiatorReach": "EveryFinding AllSucceeded",
    "ProbeHandoff-MemberReach": "EveryFinding AllSucceeded",
    "ProbeHandoff-SharedReach": "EveryFinding AllSucceeded",
    "ProbeHandoff-PeerReach": "NoLatePeer EligiblePeer",
    "ProbeHandoff-ReplyReach": "NoInterruptedProbe StopPreserved ReplyPreserved NormalResult",
}


def diagnostic_constants(model, suffix):
    if model == "PooledDiagnostic":
        mode, rule = (POOL_MODES[suffix], "guard") if suffix in POOL_MODES else POOL_CONTROLS[suffix]
        return {"Mode": f'"{mode}"', "Rule": f'"{rule}"', "Arrangement": '"self"', "CloseMode": '"wait"',
                "OtherWork": "FALSE", "Fault": '"none"'}
    if model == "ProbeCapture":
        constants = {"Guard": "FALSE" if suffix == "Wait" else "TRUE"}
        if suffix in CAPTURE_FAULTS:
            constants["ExitFault"] = f'"{CAPTURE_FAULTS[suffix]}"'
        return constants
    fault = "none" if suffix == "Progress" or suffix.endswith("Reach") else FAULTS.get(
        f"{model}-{suffix}", suffix[0].lower() + suffix[1:])
    return {"Fault": f'"{fault}"'}


def verify_diagnostic_control(name, profile):
    rule = EXPECTED[name]
    invariants = set(WITNESS_INVARIANTS.get(name, "").split())
    properties = {"NoInvalidIO"} if name in {"ProbeStartup-InvalidReach", "ProbeStartup-LocalReach"} else set()
    (properties if rule in CONTROL_PROPERTIES else invariants).add(rule)
    require(profile.invariants == invariants and profile.properties == properties,
            f"{name} must check invariants {sorted(invariants)} and properties {sorted(properties)}")


def verify_inputs(name, profile):
    """A copied profile can still run the right assertions on the wrong pool or on a restricted schedule."""
    model, _, suffix = name.partition("-")
    if model in DIAGNOSTICS:
        specification = "Check" if model == "PooledDiagnostic" else "Run"
        expected = diagnostic_constants(model, suffix)
        deadlock = model in {"RouteActivation", "CoreDemand", "PinRoute", "ProbeSetup", "ProbeStartup", "ProbeHandoff"}
    else:
        require(name in ORDINARY, f"{name}: no ordinary inputs registered")
        specification, expected, deadlock = ORDINARY[name]
    require(profile.specification == specification, f"{name} must use {specification}")
    require(profile.deadlock == deadlock, f"{name} must use CHECK_DEADLOCK {deadlock}")
    require(profile.constraints == WITNESS_LIMITS.get(name, set()) and not profile.action_constraints,
            f"{name} has an unexpected restriction on exploration")
    require(dict(profile.constants) == expected, f"{name} must use {expected}")


def verify_profile(name, profile):
    verify_inputs(name, profile)
    if name in EXPECTED:
        verify_diagnostic_control(name, profile)
        return
    model, _, suffix = name.partition("-")
    applicable = [p for p in PROMISES if p.model == model and suffix in p.profiles.split()]
    require(applicable, f"{name} needs an ordinary promise")
    for promise in applicable:
        for needed, enabled in ((promise.invariants, profile.invariants), (promise.properties, profile.properties)):
            missing = set(needed.split()) - enabled
            require(not missing, f"{name} must check {promise.decision}. Missing {sorted(missing)}")


def ordinary_profiles():
    # Start with what TLC will run. A missing promise must never shrink this list.
    declared = set()
    for model, suffixes in CHECKS.items():
        for suffix in suffixes:
            name = model + "-" + suffix
            require(name not in declared, f"{name} must be registered exactly once")
            declared.add(name)
    require(EXPECTED.keys() <= declared, f"Unregistered controls: {sorted(EXPECTED.keys() - declared)}")
    ordinary = declared - EXPECTED.keys()
    reviewed = set(ORDINARY)
    reviewed.update(model + "-Progress" for model in DIAGNOSTICS - {"PooledDiagnostic"})
    reviewed.update("PooledDiagnostic-" + mode for mode in POOL_MODES)
    require(ordinary == reviewed, f"Ordinary checks and reviewed inputs disagree: {sorted(ordinary ^ reviewed)}")
    return ordinary


def verify_obligations():
    ordinary = ordinary_profiles()
    registry = cases()
    for promise in PROMISES:
        require(promise.profiles.split() and (promise.invariants.split() or promise.properties.split()),
                f"{promise.model} needs a profile and assertions for {promise.decision}")
        require(promise.suite in TEST_MODULES, f"{promise.decision} needs Java evidence from {promise.suite}")
        if promise.example:
            case = registry.get(promise.example)
            require(case and case.model == promise.model, f"{promise.decision} needs {promise.example}")
        for suffix in promise.profiles.split():
            name = promise.model + "-" + suffix
            require(name in ordinary, f"{name} must be an ordinary check")
    profiles = ordinary | {name for name in EXPECTED if name.partition("-")[0] in DIAGNOSTICS}
    inputs = {name: (ROOT / (name + ".cfg")).read_text(encoding="utf-8") for name in sorted(profiles)}
    for name, profile in parse_profiles(inputs).items():
        verify_profile(name, profile)
