"""Show who can end a wait and which assumptions need review when the implementation changes."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

from execution_trace import parse_json, require
from scenarios import cases

HERE = Path(__file__).resolve().parent
SOURCES = HERE.parents[1] / "modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal"
BATCH_SOURCES = HERE.parents[1] / "modules/batch-module/src/main/java/org/simplejavamail"
CORE_SOURCES = HERE.parents[1] / "modules/core-module/src/main/java/org/simplejavamail"
SOURCE_DIRECTORIES = {
    "MailSendRateLimiter": SOURCES / "ratelimit",
    "BatchSupport": BATCH_SOURCES / "internal/batchsupport",
    "BatchTransportExecutor": BATCH_SOURCES / "batch",
    "BatchTransportEngine": BATCH_SOURCES / "internal/batchsupport",
    "PoolBorrowingBudget": BATCH_SOURCES / "internal/batchsupport",
    "PoolSettings": BATCH_SOURCES / "internal/batchsupport",
    "LifecycleDelegatingTransportImpl": BATCH_SOURCES / "internal/batchsupport",
    "PoolCallbackScope": CORE_SOURCES / "api/internal/batchsupport",
    "MailTransportLifecycleResolver": CORE_SOURCES / "internal/util",
    "AcquiredMailTransport": SOURCES / "util",
    "MailTransportAdapterResolver": SOURCES / "util",
    "TransportRunner": SOURCES / "util",
}
ARTIFACTS = {"jakarta.mail-api", "angus-mail", "smtp-connection-pool", "clustered-object-pool", "generic-object-pool"}
# Independent minimum coverage. A producer may disappear from the catalogue
# only after the corresponding dependency has been reconsidered here too.
REQUIRED = {
    "listener-offer": {"turn", "listener-refresh"},
    "listener-refresh": {"lease-pickup", "pool-publication"},
    "observer": {"drain", "termination"},
    "drain": {"turn", "retry", "observer", "handoff", "pool-retirement"},
    "turn": {"observer", "pool-callback", "lease-pickup", "rate-turn", "pool-room"},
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
}
JAVA_BOUNDARIES = {
    "listener-offer": {"MixedListenerProgressTest", "MixedListenerReplayTest", "PublishedPoolRoomTest",
                       "ListenerContinuityTest", "ListenerProgressTest", "DispatchAdmissionJoinTest", "CapacityDispatchTest",
                       "DispatchProgressTest", "CapacityListenerModelTest"},
    "listener-refresh": {"MixedListenerReplayTest", "PublishedPoolRoomTest",
                         "ListenerContinuityTest", "ListenerProgressTest", "WatchLifetimeTest", "SelectorRecoveryJoinTest",
                         "PoolCapacityWatchTest", "PoolRecheckTest"},
    "rate-turn": {"PoolAllowanceProgressTest", "MailSendRateLimiterTest", "RatePoolJoinTest"},
    "rate-reentry": {"PoolTimeTest", "RatePoolJoinTest", "BatchTransportSelectionTest", "PooledRateOrderTest",
                     "PoolWaitDeadlineTest", "PoolRateTimingTest", "MailSendTelemetryDiagnosticsTest"},
    "pool-room": {"PoolAllowanceProgressTest", "BatchTransportSelectionTest", "PoolTimeTest", "ZeroWaitPoolContractTest",
                  "ClaimObservationOwnershipTest", "PoolWaitDeadlineTest"},
    "retained-lease": {"RetainedPoolProgressTest", "RetainedPoolJoinTest", "BatchSwitchTest", "PoolCapacityWatchTest", "RetiredRouteMembershipTest", "RetainedRoutePolicyTest"},
    "pool-publication": {"BatchTransportExecutorShutdownTest", "PoolCallbackCloseTest"},
    "lease-pickup": {"AcquiredConnectionObservationTest", "LifecycleDelegatingTransportImplTest", "PinnedConnectionAbortTest",
                     "FailoverProviderContractTest", "RetryProviderBoundaryContractTest", "MailTransportAdapterResolverTest"},
    "pool-retirement": {"BatchTransportExecutorShutdownTest", "PoolCallbackCloseTest"},
    "pool-callback": {"PoolCallbackCloseTest", "SimpleBatchTransportSetupCleanupTest", "BatchTransportExecutorShutdownTest",
                      "OAuth2AccessTokenProviderTest"},
    "batch-drain": {"BatchTransportExecutorShutdownTest"},
    "batch-handoff": {"BatchTransportExecutorShutdownTest"},
    "batch-cleanup-launch": {"BatchTransportExecutorShutdownTest"},
    "progress-dispatch": {"MailSendProgressDispatcherTest", "MailSendProgressSmtpTest"},
}
TEST_MODULES = {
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


def verify(catalog):
    waits = catalog["waits"]
    reviewed = catalog["sources"]
    require(waits and set(catalog["dependencies"]) == ARTIFACTS, "incomplete wait or dependency inventory")
    evidence = {key for key, case in cases().items() if case.model in {"ExecutionDependencies", "SharedClose"}}
    require(REQUIRED.keys() == waits.keys(), f"Review wait inventory {REQUIRED.keys() ^ waits.keys()}")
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
            require(case in evidence, f"{name}: unknown evidence {case}")
            covered.add(case)
        for anchor in wait["sources"]:
            owner, method = anchor.split(".")
            require(owner in reviewed, f"{name}: unreviewed source {anchor}")
            affected.setdefault(owner, {}).setdefault(name, set()).add(method)
    require(covered == evidence, f"missing evidence for {evidence - covered}")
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
                declaration = (rf"^[ \t]*(?:@\w+\s+)*(?:(?:public|protected|private|static|final|synchronized)\s+)*"
                               rf"(?:<[\w., \t]+>\s+)?[\w.<>?,\[\]]+\s+{re.escape(method)}\s*"
                               rf"\([^;{{}}]*\)\s*(?:throws [\w.,\s]+)?\s*\{{")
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
    properties = {p.get("name"): p.get("value") for p in root.findall("properties/property")}
    require(run and properties.get("execution.replayRun") == run, "missing or stale Java dependency evidence")
    return [Path(path).name for path in properties["surefire.test.class.path"].split(os.pathsep)]


def graph(catalog):
    """These are possible dependencies across configurations. A cycle still needs a feasible schedule."""
    lines = ["digraph waits {"]
    for name, wait in catalog["waits"].items():
        lines.append(f'  "{name}";')
        lines.extend(f'  "{name}" -> "{producer}";' for producer in wait["producers"])
    return "\n".join([*lines, "}"])


def verify_boundary_reports(run):
    for suite, module in TEST_MODULES.items():
        folder = HERE.parents[1] / "modules" / module / "target/surefire-reports"
        files = list(folder.glob(f"TEST-*.{suite}.xml"))
        require(len(files) == 1, f"missing or ambiguous report for {suite}")
        verify_boundary_report(suite, ET.parse(files[0]).getroot(), run)


def verify_boundary_report(suite, report, run):
    properties = {p.get("name"): p.get("value") for p in report.findall("properties/property")}
    require(run and properties.get("execution.replayRun") == run, f"stale report for {suite}")
    tests = report.findall("testcase")
    require(tests and not any(child.tag in {"failure", "error", "skipped"} for test in tests for child in test),
            f"incomplete coverage for {suite}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--graph", action="store_true", help="Print possible wait dependencies in DOT format")
    parser.add_argument("--report", type=Path, help="Surefire XML from the current ExecutionDependenciesTest run")
    parser.add_argument("--run-id", help="The execution.replayRun value passed to Surefire")
    args = parser.parse_args()
    if bool(args.report) != bool(args.run_id):
        parser.error("supply --report and --run-id together")
    catalog = read()
    try:
        verify(catalog)
        if args.report:
            verify_dependencies(catalog, resolved_jars(args.report, args.run_id))
            verify_boundary_reports(args.run_id)
    except (OSError, ValueError, ET.ParseError) as error:
        sys.exit(str(error))
    if args.graph:
        print(graph(catalog))
    else:
        suffix = " and resolved dependencies" if args.report else ""
        print(f"Checked {len(catalog['waits'])} waits against {len(catalog['sources'])} source files{suffix}")


if __name__ == "__main__":
    main()
