"""Check the execution contracts. No TLC installation or Maven build is needed."""

import argparse
import hashlib
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

from execution_trace import decode, parse_json
from scenario_model import run_tlc

ROOT = Path(__file__).resolve().parent
VERSION = "1.8.0"
RELEASE = f"https://github.com/tlaplus/tlaplus/releases/download/v{VERSION}/tla2tools.jar"
SHA256 = "b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7"

# Explicit list so that deleting a model or accidentally skipping a control fails the job.
CHECKS = {
    "MixedListeners": ("Progress", "Stalled", "Full", "Safety", "Late", "Block", "Signal", "Stale", "Skip", "SignalReach", "OfferReach", "Drop", "Erase", "SiblingReach"),
    "ListenerAlarm": ("Due", "Later", "Empty", "Cancel", "Revive"),
    "ListenerRotation": ("Paused", "Active", "Forget"),
    "RetryPoolJoin": ("Progress", "Held", "DrainReach", "Success", "Second", "Freeze", "Detach", "NewsletterReach"),
    "ClaimSetup": ("Safe", "Lock", "Match", "Observer", "ReturnReach", "Cleared", "Busy", "ClearedReach"),
    "RatePoolJoin": ("Progress", "Held", "Head", "Lost", "Requeue", "Steal", "SecondReach", "Delayed", "Sleep", "DelayedReach", "Second"),
    "PoolTime": ("Bounded", "Reset", "Charge", "Pause", "DeadlineReach", "Omit", "Borrow", "Expired", "ImmediateReach", "Validation", "Grant", "Pickup", "ZeroDeadlineReach"),
    "RetainedPoolJoin": ("Progress", "Wait", "Peek", "LostReach", "SwitchReach", "First", "Merge", "Forget", "Truncate", "Skip", "WrongRoute", "CandidateLeak", "Double", "MiddleReach", "LateReach", "DiscardReach", "Reopen", "Revisit", "EarlyB", "LatePrimaryReach", "TimelyMiddleReach", "AfterBothReach"),
    "PoolCallbackJoin": ("Protected", "Draining", "Reciprocal", "Finished", "Independent", "Async",
                         "Snapshot", "Joining", "Overreach", "LateReach", "AsyncReach",
                         "Publication", "PublicationAsync", "UnguardedPublication"),
    "PoolRetirement": ("Progress", "Pair", "Early", "Launch", "Cancelled", "Forgotten",
                       "RegistrationReach", "DisposalReach", "CallbackFailure", "FailureReach"),
    "PoolRegistration": ("Safe", "Recursive", "MissedOpening", "StaleKey", "LostReplacement",
                         "SelectedReach", "ReplacementReach"),
    "LeasePickup": ("Safe", "ReadAfterDisposal", "Reused", "HealthyReach", "AcceptedReach", "PickupReach"),
    "BatchCleanupLaunch": ("Progress", "LostFailure", "SelfWait", "Reach"),
    "SharedClose": ("Same", "Siblings", "Sync", "Interrupted", "Withdraw", "Race", "Draining", "PerTarget",
                    "Split", "Repeat", "Leaked", "RefuseFirst", "Active", "LastReach", "EntryReach", "InterruptedReach",
                    "Callbacks", "CountOnly"),
    "ExecutionDependencies": ("Self", "Independent", "Accepted", "Borrowed", "Retry", "Busy",
                              "BorrowedAsync", "RetryAsync", "MissingGuard", "WrongExecutor", "GuardReach", "DrainReach",
                              "Guarded", "Overlap", "Idle", "Worker", "Operation", "WorkerAsync", "LostWorker",
                              "LostOperation", "QueueOnly", "EarlyReturn", "LostOwner", "SkipTermination",
                              "TerminationReach", "HandoffReach", "AdmissionReach"),
    "DispatchAdmissionJoin": ("Progress", "Spend"),
    "LeaseHealth": ("Safety", "Last", "Poison"),
    "Incident": ("Safety", "Last", "Forget", "Recheck", "Late", "Carry"),
    "RecheckVisit": ("Safety", "Twice", "CancelAll", "Stale"),
    "BatchSwitch": ("Safety", "Read", "Lost", "Early", "Stale"),
    "BatchRetryJoin": ("Safety", "Ends"),
    "SelectorRecoveryJoin": ("Safety", "Shared", "Silent"),
    "RetryWorkerJoin": ("Safety", "Early"),
    "ReservationExpiry": ("Safety", "Callback", "Elapsed", "Stale", "Detached"),
    "WorkerReplacement": ("Safety", "Direct", "Progress", "Stranded", "Late"),
    "RetryPermits": ("Safety", "Early", "Double"),
    "RetryTurns": ("Safety", "OldAlarm", "OldTask"),
    "AttemptCleanup": ("Safety", "Skip", "Veto"),
    "TerminalPublication": ("Safety", "Lose"),
    "RetryStopJoin": ("Progress", "Abandon"),
    "ProviderEvidence": ("Safety", "Foreign", "Stale", "Replay", "Cleanup"),
    "WatchLifetime": ("Safety", "Late", "Lost"),
    "Recovery": ("Safety", "Late", "Twin", "Early"),
    "RetainedScope": ("Safety", "Pinned", "Lost", "Rebound", "Guard", "Drain"),
    "Admission": ("Safety", "Progress", "Split", "Wait", "Jump", "Reach"),
    "AdmissionHandoff": ("Safety", "Spare", "Stale", "Jump", "Silent", "Double"),
    "AlarmInstallation": ("Safety", "Revoked"),
    "Inspection": ("Safety", "Lost", "Double"),
    "Dispatch": ("Safety", "Progress", "Rotation", "Parallel", "Advisory", "Fixed", "Lost", "Rejected", "Failed", "Reach"),
    "PoolCheck": ("Safety", "Drop", "LostWake", "SignalOnly", "RetryFailed", "Reach"),
    "Routing": ("Safety", "Progress", "Stale", "Reach", "Strict", "Replaced", "Forgotten"),
    "SendRetry": ("Safety", "Progress", "A", "Ends", "LateStop", "EarlyRelease", "EarlyStop", "Reach"),
}
EXPECTED = {
    "MixedListeners-Erase": "SiblingKeepsTurn",
    "MixedListeners-SiblingReach": "NoSibling",
    "MixedListeners-Drop": "KeepOpening",
    "MixedListeners-Late": "OrderProgress",
    "MixedListeners-Block": "BulkProgress",
    "MixedListeners-Signal": "EligibleOffer",
    "MixedListeners-Stale": "EligibleOffer",
    "MixedListeners-Skip": "Authorized",
    "MixedListeners-SignalReach": "NoLateRefresh",
    "MixedListeners-OfferReach": "NoPublishedTurn",
    "ListenerAlarm-Cancel": "DueRefresh",
    "ListenerAlarm-Revive": "EmptyStaysAsleep",
    "ListenerRotation-Forget": "EachOffered",
    "RetainedPoolJoin-AfterBothReach": "NoAfterBoth",
    "RetainedPoolJoin-TimelyMiddleReach": "NoTimelyMiddle",
    "RetainedPoolJoin-LatePrimaryReach": "NoLatePrimary",
    "RetainedPoolJoin-EarlyB": "PrefixChecked",
    "RetainedPoolJoin-Revisit": "RemainderSent",
    "RetryPoolJoin-NewsletterReach": "NoLaterGrant",
    "RetryPoolJoin-Detach": "Drained",
    "RetryPoolJoin-Freeze": "RetryFinishes",
    "RetryPoolJoin-Second": "RetryFinishes",
    "RatePoolJoin-Second": "Drains",
    "PoolTime-ZeroDeadlineReach": "NoImmediateReturn",
    "PoolTime-Pickup": "LiveBorrow",
    "PoolTime-Grant": "TimeKept",
    "PoolTime-Validation": "TimeKept",
    "RetainedPoolJoin-Reopen": "RemainderSent",
    "RetainedPoolJoin-DiscardReach": "NoDiscard",
    "RetainedPoolJoin-LateReach": "NoLate",
    "RetainedPoolJoin-MiddleReach": "NoMiddle",
    "RetainedPoolJoin-Double": "ReleasedOnce",
    "RetainedPoolJoin-CandidateLeak": "ReleasedOnce",
    "RetainedPoolJoin-WrongRoute": "PrefixChecked",
    "RetainedPoolJoin-Skip": "PrefixChecked",
    "ClaimSetup-Cleared": "StopHonored",
    "ClaimSetup-ClearedReach": "NoClearedStop",
    "ClaimSetup-Busy": "RoomBeforePickup",
    "RetryPoolJoin-DrainReach": "NoWaitingDuringDrain",
    "RetryPoolJoin-Held": "RetryFinishes",
    "ClaimSetup-ReturnReach": "NoStoppedSetup",
    "ClaimSetup-Observer": "StopHonored",
    "ClaimSetup-Match": "StopHonored",
    "ClaimSetup-Lock": "StopHonored",
    "PoolTime-ImmediateReach": "NoImmediateSetup",
    "PoolTime-Expired": "LiveReentry",
    "PoolTime-Borrow": "StartWithTime",
    "PoolTime-Omit": "TimeKept",
    "RatePoolJoin-DelayedReach": "NoDelayedTurn",
    "RatePoolJoin-Sleep": "NoStrandedPeer",
    "RatePoolJoin-Delayed": "TurnKept",
    "RetainedPoolJoin-Truncate": "RemainderSent",
    "RetainedPoolJoin-Forget": "PrefixChecked",
    "RetainedPoolJoin-Merge": "PrefixChecked",
    "RetainedPoolJoin-First": "PrefixChecked",
    "RatePoolJoin-Held": "Drains",
    "RatePoolJoin-Head": "Drains",
    "RatePoolJoin-Lost": "Drains",
    "RatePoolJoin-Requeue": "TurnKept",
    "RatePoolJoin-Steal": "TurnKept",
    "RatePoolJoin-SecondReach": "NoRepeatedMiss",
    "PoolTime-Reset": "TimeKept",
    "PoolTime-Charge": "TimeKept",
    "PoolTime-Pause": "TimeKept",
    "PoolTime-DeadlineReach": "NoDeadlineFirst",
    "RetainedPoolJoin-Wait": "BothFinish",
    "RetainedPoolJoin-Peek": "BothFinish",
    "RetainedPoolJoin-LostReach": "NoLostPlace",
    "RetainedPoolJoin-SwitchReach": "NoReturnToPrimary",
    "PoolCallbackJoin-UnguardedPublication": "Settled",
    "PoolRetirement-CallbackFailure": "RetirementFinishes",
    "PoolRetirement-FailureReach": "NoFailedDisposal",
    "PoolRegistration-Recursive": "OneInitializer",
    "PoolRegistration-MissedOpening": "OpeningDelivered",
    "PoolRegistration-StaleKey": "OnlyCurrent",
    "PoolRegistration-LostReplacement": "ReplacementSurvives",
    "PoolRegistration-SelectedReach": "NoSelectedOpening",
    "PoolRegistration-ReplacementReach": "NoLateReplacement",
    "LeasePickup-ReadAfterDisposal": "HeldUntilReturned",
    "LeasePickup-Reused": "NeverBorrowAborted",
    "LeasePickup-HealthyReach": "NoHealthyWitness",
    "LeasePickup-AcceptedReach": "NoAcceptedAbortWitness",
    "LeasePickup-PickupReach": "NoPickupWitness",
    "PoolCallbackJoin-Snapshot": "Settled",
    "PoolCallbackJoin-Joining": "Settled",
    "PoolCallbackJoin-Overreach": "NoSpuriousRefusal",
    "PoolCallbackJoin-LateReach": "NoLateRoute",
    "PoolCallbackJoin-AsyncReach": "NoAsyncDrain",
    "PoolRetirement-Pair": "WorkerPair",
    "PoolRetirement-Early": "OwnsWork",
    "PoolRetirement-Launch": "RetirementFinishes",
    "PoolRetirement-Cancelled": "RetirementFinishes",
    "PoolRetirement-Forgotten": "TracksRegistration",
    "PoolRetirement-RegistrationReach": "NoLateRegistration",
    "PoolRetirement-DisposalReach": "NoDisposedLease",
    "BatchCleanupLaunch-LostFailure": "Producer",
    "BatchCleanupLaunch-SelfWait": "LauncherFree",
    "BatchCleanupLaunch-Reach": "NoRetryWitness",
    "SharedClose-CountOnly": "Settles",
    "SharedClose-PerTarget": "Settles",
    "SharedClose-Split": "Settles",
    "SharedClose-Repeat": "Settles",
    "SharedClose-Leaked": "NoLostPermit",
    "SharedClose-RefuseFirst": "NoUnnecessaryRefusal",
    "SharedClose-Active": "NoUnnecessaryRefusal",
    "SharedClose-LastReach": "NoConcurrentWait",
    "SharedClose-EntryReach": "NoClosedEntry",
    "SharedClose-InterruptedReach": "NoInterruptedWait",
    "ExecutionDependencies-LostWorker": "ObserverReturns",
    "ExecutionDependencies-LostOperation": "ObserverReturns",
    "ExecutionDependencies-QueueOnly": "ObserverReturns",
    "ExecutionDependencies-EarlyReturn": "CloseMeansDrained",
    "ExecutionDependencies-LostOwner": "CorrectLifetime",
    "ExecutionDependencies-SkipTermination": "WorkerTerminated",
    "ExecutionDependencies-TerminationReach": "NoTerminationWitness",
    "ExecutionDependencies-HandoffReach": "NoHandoffWitness",
    "ExecutionDependencies-AdmissionReach": "NoAdmissionWitness",
    "ExecutionDependencies-Borrowed": "ObserverReturns",
    "ExecutionDependencies-Retry": "ObserverReturns",
    "ExecutionDependencies-Busy": "ObserverReturns",
    "ExecutionDependencies-MissingGuard": "ObserverReturns",
    "ExecutionDependencies-WrongExecutor": "ObserverReturns",
    "ExecutionDependencies-GuardReach": "NoRejectionWitness",
    "ExecutionDependencies-DrainReach": "NoDrainWitness",
    "AttemptCleanup-Veto": "HistoryIndependent",
    "TerminalPublication-Lose": "KnownResult",
    "RetryStopJoin-Abandon": "StillReportable",
    "DispatchAdmissionJoin-Spend": "BothOffered",
    "LeaseHealth-Last": "NeverRehabilitate",
    "LeaseHealth-Poison": "PreserveReuse",
    "Incident-Last": "NoBypass",
    "Incident-Forget": "NoBypass",
    "Incident-Recheck": "NoBypass",
    "Incident-Late": "NoBypass",
    "Incident-Carry": "CleanRecovery",
    "RecheckVisit-Twice": "SingleBackoff",
    "RecheckVisit-CancelAll": "LocalCancellation",
    "RecheckVisit-Stale": "ReplacementOwns",
    "BatchSwitch-Read": "NoReadAfterStop",
    "BatchSwitch-Lost": "ReleaseBoth",
    "BatchSwitch-Early": "KeepMiddle",
    "BatchSwitch-Stale": "FenceBorrower",
    "BatchRetryJoin-Ends": "MiddleGuard",
    "SelectorRecoveryJoin-Shared": "WakeSurvives",
    "SelectorRecoveryJoin-Silent": "WithdrawalWakes",
    "RetryWorkerJoin-Early": "RetryPlace",
    "ReservationExpiry-Elapsed": "TimeLimitsConsumption",
    "ReservationExpiry-Stale": "SuccessorOwnsPlace",
    "ReservationExpiry-Detached": "NoLateEntry",
    "WorkerReplacement-Stranded": "NoStrandedTurn",
    "WorkerReplacement-Late": "SoleOwner",
    "RetryPermits-Early": "Balanced",
    "RetryPermits-Double": "Balanced",
    "RetryTurns-OldAlarm": "ObsoleteAlarm",
    "RetryTurns-OldTask": "ObsoleteTask",
    "AttemptCleanup-Skip": "BothReleases",
    "ProviderEvidence-Foreign": "OwnReceipt",
    "ProviderEvidence-Stale": "FreshEntry",
    "ProviderEvidence-Replay": "RetryOnlyRefusal",
    "ProviderEvidence-Cleanup": "CleanupStopsReplay",
    "WatchLifetime-Late": "NoRetiredReply",
    "WatchLifetime-Lost": "SubscriptionsLive",
    "Recovery-Late": "OlderCannotOverrule",
    "Recovery-Twin": "ExclusiveRecheck",
    "Recovery-Early": "WaitForDisposal",
    "RetainedScope-Pinned": "CallbackStaysPinned",
    "RetainedScope-Guard": "RecheckGuarded",
    "RetainedScope-Drain": "DrainingKeepsAdmission",
    "RetainedScope-Lost": "ReplacementReleased",
    "RetainedScope-Rebound": "OriginalMembership",
    "AdmissionHandoff-Double": "OneOfferPerPlace",
    "AdmissionHandoff-Stale": "NoHiddenOpening",
    "AdmissionHandoff-Jump": "RespectWaiters",
    "AdmissionHandoff-Silent": "SparePublished",
    "Inspection-Lost": "WakeStillOwned",
    "Inspection-Double": "OneInspector",
    "Dispatch-Rejected": "RejectionWaitsForSignal",
    "Dispatch-Failed": "FailureNeedsPool",
    "PoolCheck-SignalOnly": "ExpiryParksWithoutWake",
    "PoolCheck-RetryFailed": "FailedCheckNeedsSignal",
    "Routing-Forgotten": "RefusalPreserved",
    "SendRetry-EarlyStop": "TurnOwnership",
    "AlarmInstallation-Revoked": "AlarmRejection",
    "Admission-Split": "RetirementReturnsGrants",
    "Admission-Wait": "EventuallyRetired",
    "Admission-Jump": "Fifo",
    "Admission-Reach": "NoTransferWitness",
    "PoolCheck-LostWake": "WakeSurvivesExpiry",
    "SendRetry-EarlyRelease": "WorkerHeldThroughCompletion",
    "SendRetry-LateStop": "AcceptedOutcome",
    "PoolCheck-Drop": "RefreshAfterChange",
    "PoolCheck-Reach": "NoPoolWitness",
    "Dispatch-Fixed": "Turn",
    "Dispatch-Advisory": "BothAdmitted",
    "Dispatch-Lost": "NoLostWake",
    "Dispatch-Reach": "NoOverlapWitness",
    "Routing-Strict": "NoStrictWitness",
    "Routing-Replaced": "NoReplacementWitness",
    "Routing-Stale": "ChoosesAvailablePeer",
    "Routing-Reach": "NoPreparedPeerWitness",
    "SendRetry-A": "CannotWaitOnSelf",
    "SendRetry-Ends": "CannotWaitOnSelf",
    "SendRetry-Reach": "NoInlineRetryWitness",
}
EXPLAIN = {
    "SiblingKeepsTurn": "A notification between connection return and worker release erased the grant opportunity.",
    "NoSibling": "A sibling saw the returned connection while Bulk still held the worker.",
    "KeepOpening": "An opening during inspection was forgotten when the busy answer arrived.",
    "OrderProgress": "Bulk can take every opening before the shared inspection sees room.",
    "BulkProgress": "An unanswered route inspection holds up an independent outbox.",
    "EligibleOffer": "A busy or obsolete registration qualified Orders for a turn.",
    "Authorized": "Orders entered after the chosen route lost room or eligibility.",
    "NoLateRefresh": "A release overtook the reply to a busy inspection.",
    "NoPublishedTurn": "The original pool has room when Orders comes up for consideration.",
    "DueRefresh": "A second lookup withdrew the only wake for an earlier negative result.",
    "EmptyStaysAsleep": "A timer restarted a reader that was waiting for an application wake.",
    "EachOffered": "Retiring a listener loses its successor’s turn while another listener keeps advancing.",
    "NoAfterBoth": "B refused after both checks. The current email continued on C.",
    "NoTimelyMiddle": "B refused before its check. The second email stayed unread.",
    "NoLatePrimary": "A refused after its check. The current email continued on C.",
    "NoLaterGrant": "A second newsletter still needed its turn after the other Mailer closed.",
    "Drained": "The closing Mailer drained before a borrower returned.",
    "NoImmediateReturn": "An immediate claim ran out of overall time and returned its lease.",
    "LiveBorrow": "A caller accepted a lease after its time ran out.",
    "NoDiscard": "The rejected B and original C were each returned once.",
    "NoLate": "An incident during retirement did not undo an approved replacement.",
    "NoMiddle": "The batch moved to B after a successful claim.",
    "ReleasedOnce": "A rejected candidate escaped cleanup or was returned twice.",
    "NoClearedStop": "The observer consumed an interrupt and the next caller borrowed after disposal.",
    "RoomBeforePickup": "The next caller took an occupied place.",
    "NoWaitingDuringDrain": "A returning retry needs room while its destination is draining.",
    "RetryFinishes": "A retry, a borrower, shutdown or another sender could not finish.",
    "NoStoppedSetup": "A fresh caller can acquire after abandoned setup.",
    "StopHonored": "A stopped operation made a capacity decision or started provider setup.",
    "NoImmediateSetup": "An immediate claim completed four ticks of work before the overall deadline.",
    "LiveReentry": "A sender restored its place after the borrowing budget ran out.",
    "StartWithTime": "The borrower started setup after exhausting a positive limit.",
    "NoDelayedTurn": "The next newsletter waits while the woken invoice has yet to resume.",
    "NoStrandedPeer": "The invoice parked after losing a place without waking its followers.",
    "RemainderSent": "The batch stopped before reading email two on an authorized route.",
    "PrefixChecked": "The batch checked the wrong stages before adopting its next route.",
    "Drains": "A preparation turn or missed return prevents the sender or its peer from finishing.",
    "TurnKept": "Re-entry displaced a grant or discarded the earlier rate position.",
    "NoRepeatedMiss": "A competing borrower won another opening.",
    "TimeKept": "The recorded pool or overall time disagrees with the elapsed intervals.",
    "NoDeadlineFirst": "The overall deadline can end the wait with pool time left.",
    "BothFinish": "A batch waited for another borrower while retaining a usable connection.",
    "NoLostPlace": "A batch lost the selected place and continued on its retained connection.",
    "NoReturnToPrimary": "A batch switched before reading the next email.",
    "NoFailedDisposal": "The resource reports failure and the pool completes its remaining cleanup.",
    "OneInitializer": "Reentrant creation opened another pair of workers for the same registration.",
    "OpeningDelivered": "The later initializer left a waiting selector without a signal.",
    "OnlyCurrent": "A failed initializer left the retired registration in the registry.",
    "ReplacementSurvives": "Removing the old registration by key also removed its replacement.",
    "NoSelectedOpening": "A selected claimant completed initialization and restored the capacity signal.",
    "NoLateReplacement": "Retirement disposed the old worker pair without losing the replacement.",
    "HeldUntilReturned": "Disposal erased the only handles before the borrower could release the tracked lease.",
    "NeverBorrowAborted": "A successful provider reply obscured an aborted connection.",
    "NoHealthyWitness": "A healthy connection remains available to the next borrower.",
    "NoAcceptedAbortWitness": "A stop after acceptance leaves the receipt intact and the next borrower gets a fresh connection.",
    "NoPickupWitness": "The borrower can finish pickup after an immediate stop and final disposal.",
    "Settled": "A physical callback can wait for work which still needs that callback to return.",
    "NoSpuriousRefusal": "The restriction reached an ordinary caller.",
    "NoLateRoute": "An admitted send can still need the pool after a close request.",
    "NoAsyncDrain": "The send can choose the occupied pool after a nonblocking shutdown request.",
    "WorkerPair": "The first worker survives a failed second start.",
    "OwnsWork": "A worker is still checking allocation permission when the pool reports completion.",
    "TracksRegistration": "Retirement forgot a pool before its creation or disposal settled.",
    "RetirementFinishes": "The only path to cleanup was cancelled, failed to start or exited on a callback failure.",
    "NoLateRegistration": "Retirement can overtake startup while a caller cancels its own view.",
    "NoDisposedLease": "A cancelled view leaves the last lease and retirement able to finish.",
    "Producer": "A failed cleanup launch left the first caller waiting without a worker.",
    "LauncherFree": "Blocking close waited for the worker its own caller had to start.",
    "NoRetryWitness": "A second cleanup worker starts while the original view retains the launch failure.",
    "Settles": "Both observers waited, preventing the work they need from finishing.",
    "NoLostPermit": "An interrupted worker still counts as a blocking caller.",
    "NoUnnecessaryRefusal": "A close with an independent path to progress was refused.",
    "NoConcurrentWait": "Only the last of two competing waits was refused.",
    "NoInterruptedWait": "Another worker could wait after the first interrupted its close.",
    "NoClosedEntry": "A late send was refused after closure won the admission race.",
    "CloseMeansDrained": "The caller returned from blocking close before cleanup had settled.",
    "CorrectLifetime": "A delegated retry lost its selected Mailer while it still needed the provider.",
    "WorkerTerminated": "Shutdown completed with the owner's worker still in use.",
    "NoTerminationWitness": "The owner has drained its own sends but the borrower still occupies a worker.",
    "NoHandoffWitness": "The retry has a place and must still wait for physical queue pickup.",
    "NoAdmissionWitness": "The worker cannot wait for an admitted send even before it queues.",
    "ObserverReturns": "The caller inside the result observer waits for work that needs its worker.",
    "NoRejectionWitness": "The self-close guard rejected shutdown while the Mailer was open.",
    "NoDrainWitness": "The other Mailer still has work on its own worker when the observer waits for closure.",
    "HistoryIndependent": "An optional history write changed the submission decision.",
    "KnownResult": "Optional reporting erased this send's terminal evidence.",
    "StillReportable": "Cancelling an alarm stranded the stopped send before reporting.",
    "BothOffered": "An opening between visits repeatedly bypassed the same ready listener.",
    "NeverRehabilitate": "A later local refusal returned a failed connection to the pool.",
    "PreserveReuse": "A local compatibility refusal alone invalidated a reusable lease.",
    "CleanRecovery": "An earlier incident still restricts a destination after recovery.",
    "NoBypass": "The caller skipped a destination despite an outstanding restriction.",
    "SingleBackoff": "Two setup attempts increased backoff twice in one visit.",
    "LocalCancellation": "Closing one visit silenced an independent observation.",
    "ReplacementOwns": "An old visit cleared a replacement owner.",
    "NoReadAfterStop": "The iterator advanced after a stop during replacement.",
    "ReleaseBoth": "The batch lost its new lease when retiring the previous one.",
    "KeepMiddle": "An intermediate Mailer drained before the old scope finished.",
    "FenceBorrower": "The old abort action reached a later borrower.",
    "MiddleGuard": "A retained retry could wait on its own intermediate Mailer during shutdown.",
    "WithdrawalWakes": "A recheck owner withdrew without signalling the waiting selector.",
    "WakeSurvives": "Retiring one watch silenced the waiting selector on the same recovery.",
    "RetryPlace": "A retry lost its place while its completion was still waiting for the reporter.",
    "TimeLimitsConsumption": "An elapsed place reached the worker before its alarm ran.",
    "SuccessorOwnsPlace": "A stale alarm took the successor’s place.",
    "NoLateEntry": "A retired callback entered during a late installation.",
    "NoStrandedTurn": "A failed replacement left accepted work in the queue.",
    "SoleOwner": "A late handoff failure returned a running worker’s place.",
    "BothReleases": "Recording history skipped transport or allowance cleanup.",
    "Balanced": "A retry permit was returned before pickup or more than once.",
    "ObsoleteAlarm": "An earlier timer overtook the currently parked retry.",
    "ObsoleteTask": "An earlier executor task entered the provider for a later turn.",
    "OwnReceipt": "An unrelated failure replaced this email’s receipt during provider lookup.",
    "FreshEntry": "A new provider invocation still carried an earlier refusal.",
    "RetryOnlyRefusal": "A lost reply allowed another submission.",
    "CleanupStopsReplay": "A temporary refusal was retried after cleanup failed.",
    "NoRetiredReply": "A retired watch published a late pool reply.",
    "SubscriptionsLive": "A failed switch discarded the subscription to the next pool.",
    "OlderCannotOverrule": "A stale connection result displaced a newer owner.",
    "ExclusiveRecheck": "Two visits took the same due recheck.",
    "WaitForDisposal": "A physical failure became visible before disposal.",
    "CallbackStaysPinned": "A recovered primary moved an open callback to another connection.",
    "ReplacementReleased": "A failed close lost the newly acquired connection.",
    "RecheckGuarded": "A replacement setup lost the earlier owner's self-wait guard.",
    "DrainingKeepsAdmission": "The returning batch tried to re-admit a draining intermediate Mailer.",
    "OriginalMembership": "A replacement joined a batch already in progress.",
    "OneOfferPerPlace": "A held grant was counted again when offering the spare place.",
    "NoHiddenOpening": "A withdrawn listener hid an opening until its task resumed.",
    "RespectWaiters": "An immediate request overtook a live waiter.",
    "SparePublished": "A waiter took its place without announcing the spare opening.",
    "WakeStillOwned": "A wake arrived after the last read and nobody scheduled the next inspection.",
    "OneInspector": "Two requests posted two workers for the same inspection.",
    "RejectionWaitsForSignal": "The dispatcher repeated a rejected offer without a fresh signal.",
    "FailureNeedsPool": "Returning an admission place restarted a failed pool check.",
    "ExpiryParksWithoutWake": "A pool signal alone restarted a source after its grant expired.",
    "FailedCheckNeedsSignal": "An unreadable pool caused another lookup without a fresh signal.",
    "RefusalPreserved": "Retiring a member erased its refusal before the next stage checked its policy.",
    "TurnOwnership": "A cancelled turn gave up its place before reporting started.",
    "AlarmRejection": "A timer rejection hid the revocation of a timed reservation during shutdown.",
    "RetirementReturnsGrants": "The listener retired with a place or callback still outstanding.",
    "EventuallyRetired": "Closing depends on an external task that may never run.",
    "Fifo": "A later request overtook the head of the line.",
    "Turn": "The same eligible listener can miss every offer.",
    "BothAdmitted": "Both dispatchers run, but one keeps losing the last place.",
    "WakeSurvivesExpiry": "An expired place put new work back to sleep.",
    "WorkerHeldThroughCompletion": "Cleanup returned a running worker before result callbacks finished.",
    "AcceptedOutcome": "A late stop overwrote a confirmed acceptance or its cleanup failure.",
    "RefreshAfterChange": "A pool change was lost during an unsuccessful check.",
    "NoPoolWitness": "A pool changes while the grant expires during a final check.",
    "NoLostWake": "An old empty read put a newly woken source back to sleep.",
    "ChoosesAvailablePeer": "A busy peer hid another member with room.",
    "CannotWaitOnSelf": "Closing a retained Mailer could wait on its own handoff.",
    "NoTransferWitness": "A consumed grant can outlive its registration as an admitted send.",
    "NoOverlapWitness": "A callback can finish after a newer wake and another entry.",
    "NoInlineRetryWitness": "The executor can run a retry inline.",
    "NoStrictWitness": "A stricter stage remembers a refusal after the peer leaves.",
    "NoReplacementWitness": "Reusing a key cannot add a new member to an active traversal.",
    "NoPreparedPeerWitness": "A later member can prepare the message.",
}


def verify(path):
    if hashlib.sha256(path.read_bytes()).hexdigest() != SHA256:
        raise ValueError(f"{path} does not match the TLA+ {VERSION} release")


def checker(supplied):
    if supplied:
        verify(supplied)
        return supplied.resolve()
    jar = Path.home() / ".cache" / "simple-java-mail" / "tlc" / VERSION / "tla2tools.jar"
    if not jar.exists():
        jar.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=jar.parent) as tmp:
            candidate = Path(tmp) / jar.name
            with urllib.request.urlopen(RELEASE, timeout=60) as response, candidate.open("wb") as target:
                shutil.copyfileobj(response, target)
            verify(candidate)
            candidate.replace(jar)
    verify(jar)
    return jar


def action_trace(output):
    """Show the sequence and any repeating cycle without printing the internal states."""
    actions = []
    for repeat, number, action in re.findall(r"^(State |Back to state )(\d+): <([^>]+)>", output, re.M):
        step = action.split(" line ")[0]
        if step == "Initial predicate":
            continue
        if repeat.startswith("Back"):
            step += f" (repeat from {number})"
        actions.append(step)
    return " -> ".join(actions)


def check_result(name, code, output):
    states = re.findall(r"(?m)^[\d,.]+ states generated, ([\d,.]+) distinct states found, 0 states left on queue\.?\s*$", output)
    errors = re.findall(r"^Error: (.*)", output, re.MULTILINE)
    expected = EXPECTED.get(name)
    if not expected:
        completed = "Model checking completed. No error has been found." in output
        if code or errors or not completed or not states or int(re.sub(r'\D', '', states[-1])) < 2:
            raise ValueError("incomplete or unsuccessful check")
        return f"{states[-1]} states"
    violation = re.compile(r"(?:Invariant|Temporal property|Action property) " + expected + r" (?:is|was) violated\.")
    if code not in (12, 13) or not errors or not violation.fullmatch(errors[0]) or "State 1:" not in output:
        raise ValueError(f"expected a trace violating {expected}, got exit {code} and {errors[:1]}")
    if any(not e.startswith(("The behavior up to", "The following behavior constitutes")) for e in errors[1:]):
        raise ValueError(f"unexpected diagnostics {errors[1:]}")
    return EXPLAIN[expected]


DEPENDENCIES = {
    "RetryPoolJoin": ("ExecutionDependencies", "RatePoolJoin"),
    "RetainedPoolJoin": ("BatchSwitch", "Incident"),
    "LeasePickup": ("ProviderEvidence", "LeaseHealth"),
    "PoolCallbackJoin": ("ExecutionDependencies",),
    "TerminalPublication": ("ProviderEvidence",),
    "RetryStopJoin": ("SendRetry",),
    "DispatchAdmissionJoin": ("Dispatch",),
    "AttemptCleanup": ("ProviderEvidence",),
    "BatchRetryJoin": ("RetainedScope", "ProviderEvidence"),
    "SelectorRecoveryJoin": ("WatchLifetime", "Recovery", "Routing"),
    "RetryWorkerJoin": ("SendRetry", "Admission", "WorkerReplacement"),
    "AlarmInstallation": ("Admission",),
    "AdmissionHandoff": ("Admission",),
    "ReservationExpiry": ("Admission",),
    "RetryTurns": ("SendRetry",),
}


def check(jar, model, case, reports):
    name = f"{model}-{case}"
    with tempfile.TemporaryDirectory() as working:
        folder = Path(working)
        for module in DEPENDENCIES.get(model, ()):
            dependency = module + ".tla"
            shutil.copyfile(ROOT / dependency, folder / dependency)
        for file in (f"{model}.tla", f"{name}.cfg"):
            shutil.copyfile(ROOT / file, folder / file)
        log = reports / f"{name}.log"
        dump = reports / f"{name}.json"
        code, output = run_tlc(jar, folder, model, f"{name}.cfg", log, dump)
    try:
        detail = check_result(name, code, output)
    except ValueError:
        print(action_trace(output) or output[-1000:], file=sys.stderr)
        raise
    label = "checked"
    if name in EXPECTED:
        label = "witness" if case.endswith("Reach") or name in {"Routing-Strict", "Routing-Replaced"} else "expected failure"
    print(f"{name} [{label}] {detail}", flush=True)
    if name in EXPECTED:
        trace = decode(parse_json(dump.read_text(encoding="utf-8")), model)
        print(f"  {action_trace(output)}", flush=True)
        return trace


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", type=Path, help="Local copy of the pinned tla2tools.jar for offline runs")
    parser.add_argument("--model", choices=CHECKS, action="append", help="Limit checks to a model. Repeatable.")
    parser.add_argument("--reports", type=Path, default=ROOT / "target", help="Directory for TLC logs")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--verify-scenarios", action="store_true", help="Check all reviewed scenarios against TLC")
    mode.add_argument("--propose-scenarios", type=Path, metavar="DIR", help="Write proposals to an empty directory")
    args = parser.parse_args()
    args.reports.mkdir(parents=True, exist_ok=True)
    jar = checker(args.jar)
    failures = []
    declared = {f"{model}-{case}.cfg" for model, cases in CHECKS.items() for case in cases}
    present = {p.name for p in ROOT.glob("*.cfg")}
    if present != declared:
        sys.exit(f"Configuration list disagrees with check.py: {sorted(present ^ declared)}")
    if args.verify_scenarios or args.propose_scenarios:
        if args.model:
            parser.error("scenario checks require the complete reference inventory")
        from scenarios import scenarios
        try:
            scenarios(jar, args.reports, check, args.propose_scenarios)
        except (OSError, ValueError, subprocess.TimeoutExpired) as error:
            sys.exit(f"{error} (details in {args.reports})")
        return
    for model in args.model or CHECKS:
        for case in CHECKS[model]:
            try:
                check(jar, model, case, args.reports)
            except (OSError, ValueError, subprocess.TimeoutExpired) as error:
                failures.append(f"{model}-{case}: {error}")
    if failures:
        sys.exit("\n".join(failures) + f"\nDetails in {args.reports}")


if __name__ == "__main__":
    main()
