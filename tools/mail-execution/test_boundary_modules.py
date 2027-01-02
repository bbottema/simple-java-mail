"""Check module selection and process evidence using isolated Surefire report trees."""
import contextlib
import io
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET

import wait_contracts
from boundary_evidence import qualified_class, required_cases
from test_report_evidence import complete_report


class BoundaryModulesTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.modules = Path(work.name)
        modules = patch.object(wait_contracts, "MODULES", self.modules)
        modules.start()
        self.addCleanup(modules.stop)

    def write_report(self, module, suite, report):
        path = self.modules / module / "target/surefire-reports" / f"TEST-{qualified_class(suite)}.xml"
        path.parent.mkdir(parents=True, exist_ok=True)
        ET.ElementTree(report).write(path)
        return path

    def test_list_only_additional_suites_for_the_selected_modules(self):
        def selection(*extra):
            output = io.StringIO()
            with patch.object(sys, "argv", ["wait_contracts.py", "--list-tests", *extra]), contextlib.redirect_stdout(output):
                wait_contracts.main()
            names = output.getvalue().strip().split(",")
            self.assertEqual(len(names), len(set(names)))
            return set(names)

        library = selection()
        self.assertIn("MailSendRetryHandoffTest", library)
        self.assertTrue({
            "secondTurnStartupFailureBeforeStart",
            "thirdTurnCancellationAfterRead",
            "thirdTurnDeadlineAfterRead",
            "cancellationBeforeEnqueueWorkerOnTime",
            "cancellationBeforeEnqueueWorkerLate",
            "rejectedRetryKeepsItsPlaceWhenWorkerExitsBeforeReporting"
        }.issubset(required_cases("MailSendRetryHandoffTest")))
        self.assertNotIn("MixedListenerReplayTest", library)
        daemon = {"CliTlsConfigurationTest", "DaemonStartupConfigurationProcessTest", "CliSelectedMailerProfileTest", "DaemonProcessLauncherTest",
                  "DaemonExecutionAdmissionTest", "RequestLedgerTest", "DaemonControlSaturationProcessTest",
                  "DaemonMailerRegistryTest", "DaemonExistingMailerLeaseTest", "DaemonMailerRegistryEvictionTest",
                  "DaemonMailerRegistryShutdownTest", "DaemonShutdownTest", "DaemonBoundedShutdownProcessTest",
                  "DaemonShutdownNetworkTest", "DaemonShutdownRelayTest"}
        self.assertFalse(daemon & library)
        self.assertEqual(library | daemon, selection("--include-cli"))

    def test_combined_verification_requires_current_owned_reports_for_both_modules(self):
        for suite, module in wait_contracts.TEST_MODULES.items():
            if module != "cli-module":
                self.write_report(module, suite, complete_report(suite))
        wait_contracts.verify_boundary_reports("current")
        with self.assertRaisesRegex(ValueError, "missing"):
            wait_contracts.verify_boundary_reports("current", include_cli=True)

        for suite, module in wait_contracts.TEST_MODULES.items():
            if module == "cli-module":
                self.write_report(module, suite, complete_report(suite))
        wait_contracts.verify_boundary_reports("current", include_cli=True)
        for suite in ("RequestLedgerTest", "DaemonShutdownReplayTest"):
            with self.subTest(suite=suite):
                report = complete_report(suite)
                stamp = report.find("properties/property[@name='execution.replayRun']")
                stamp.set("value", "old")
                path = self.write_report("cli-module", suite, report)
                stamp.set("value", "current")
                self.write_report("simple-java-mail", suite, report)
                with self.assertRaisesRegex(ValueError, "stale"):
                    wait_contracts.verify_boundary_reports("current", include_cli=True)
                path.unlink()
                with self.assertRaisesRegex(ValueError, "missing"):
                    wait_contracts.verify_boundary_reports("current", include_cli=True)
                self.write_report("cli-module", suite, report)

    def test_dependency_report_must_come_from_the_main_module_even_when_including_cli(self):
        suite = "ExecutionDependenciesTest"
        self.write_report("simple-java-mail", suite, complete_report(suite))
        path = self.write_report("cli-module", suite, complete_report(suite))
        for flags in ([], ["--include-cli"]):
            args = ["wait_contracts.py", "--report", str(path), "--run-id", "current", *flags]
            with patch.object(sys, "argv", args), self.assertRaisesRegex(SystemExit, "main module"):
                wait_contracts.main()

    def test_a_second_output_block_cannot_repeat_or_misattribute_a_daemon_replay(self):
        suite = "DaemonShutdownReplayTest"
        report = complete_report(suite)
        test = report.find("testcase")
        for marker in (test.findtext("system-out"), "SJM-REPLAY daemon-admission-shared\n"):
            extra = ET.SubElement(test, "system-out")
            extra.text = marker
            with self.subTest(marker=marker), self.assertRaisesRegex(ValueError, "duplicate replay marker"):
                wait_contracts.verify_boundary_report(suite, report, "current")
            test.remove(extra)

    def test_surefire_can_record_the_exact_platform_assumption_in_the_stack_trace(self):
        suite = "DaemonBoundedShutdownProcessTest"
        method = "signalShutdownKeepsItsConventionalExitStatus"
        report = complete_report(suite)
        test = next(test for test in report.findall("testcase") if test.get("name") == method)
        skip = ET.SubElement(test, "skipped", type="org.opentest4j.TestAbortedException")
        skip.text = ("org.opentest4j.TestAbortedException: Assumption failed: "
                     "Process.destroy does not deliver Unix SIGTERM on Windows\n\tat org.junit.jupiter.api.Assumptions")
        with patch.object(wait_contracts.os, "name", "nt"):
            wait_contracts.verify_boundary_report(suite, report, "current")
            skip.text = "other reason\n" + skip.text
            with self.assertRaisesRegex(ValueError, "incomplete"):
                wait_contracts.verify_boundary_report(suite, report, "current")

    def test_only_the_exact_process_assumption_may_skip_its_named_variant(self):
        assumptions = (
            ("DaemonBoundedShutdownProcessTest", "signalShutdownKeepsItsConventionalExitStatus",
             "Process.destroy does not deliver Unix SIGTERM on Windows"),
            ("DaemonBoundedShutdownProcessTest", "uncooperativeCommandsRetainUncertainResultsUntilProcessExit",
             "The runtime selected its supported TCP fallback"),
            ("DaemonControlSaturationProcessTest", "statusAndStopRemainResponsiveWithEightSlowSmtpCommands",
             "The local runtime selected its supported TCP fallback instead of Unix-domain sockets"),
            ("DaemonControlSaturationProcessTest",
             "fullExecutionReplyCapacityRejectsOverflowAndStopRefusesUnadmittedCommands(boolean)[2]",
             "The local runtime selected its supported TCP fallback instead of Unix-domain sockets"),
        )
        for suite, name, reason in assumptions:
            with self.subTest(name=name):
                report = complete_report(suite)
                test = next(test for test in report.findall("testcase") if test.get("name") == name)
                skip = ET.SubElement(test, "skipped", message="Assumption failed: " + reason)
                with patch.object(wait_contracts.os, "name", "nt"):
                    wait_contracts.verify_boundary_report(suite, report, "current")
                if "Windows" in reason:
                    with patch.object(wait_contracts.os, "name", "posix"), self.assertRaisesRegex(ValueError, "incomplete"):
                        wait_contracts.verify_boundary_report(suite, report, "current")
                skip.set("message", "another reason")
                with self.assertRaisesRegex(ValueError, "incomplete"):
                    wait_contracts.verify_boundary_report(suite, report, "current")
                test.remove(skip)
                other = next(t for t in report.findall("testcase") if t != test)
                ET.SubElement(other, "skipped", message="Assumption failed: " + reason)
                with self.assertRaisesRegex(ValueError, "incomplete"):
                    wait_contracts.verify_boundary_report(suite, report, "current")
