"""Reject incomplete Java evidence independently of the model checker and Maven."""
import copy
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

import wait_contracts
from boundary_evidence import METHODS, PROBE_HANDOFF, qualified_class, required_cases
from scenarios import cases


PARSER_CASES = (
    "eitherCompleteHistoryIsLegal",
    "cannotSwitchHistoriesMidwayThroughARace",
    "checkpointOrderAndCompletionMatter",
    "aMarkerRequiresEveryReplayOfThisFixtureToFinishOnce",
    "bothReadersRejectTheSameInvalidFixtures",
    "badFixturesFailBeforeScheduling",
    "workerReplayReportsTheRegisteredSuiteAtTheFirstDivergence",
    "joinedSchedulesCannotChangeTheCompetingOwnersOrEnableFaults",
    "aShutdownReplayCannotChangeItsWorkerOrEnableTheBlockingControl",
    "rejectMismatchedModelAndDriverConfigurationsBeforeOpeningTheServer",
)


def report_for(suite, names=("unrelated",), selection=None):
    full = qualified_class(suite)
    report = ET.Element("testsuite", name=full)
    properties = ET.SubElement(report, "properties")
    ET.SubElement(properties, "property", name="execution.replayRun", value="current")
    if selection is not None:
        ET.SubElement(properties, "property", name="test", value=selection)
    for name in names:
        ET.SubElement(report, "testcase", name=name, classname=full)
    return report


def complete_report(suite):
    report = report_for(suite, sorted(required_cases(suite)), selection=suite)
    names = sorted(name for name, case in cases().items() if case.profile.suite == suite)
    for index, name in enumerate(names, 1):
        test = ET.SubElement(report, "testcase", name=f"replay(ExecutionScenario)[{index}]", classname=qualified_class(suite))
        ET.SubElement(test, "system-out").text = "SJM-REPLAY " + name + "\n"
    return report


class BoundaryReportTest(unittest.TestCase):
    def test_strict_and_permitted_unknown_replays_are_not_interchangeable(self):
        suite = "PinRouteTest"
        report = complete_report(suite)
        wait_contracts.verify_boundary_report(suite, report, "current")
        first, last = report.findall("testcase/system-out")[-2:]
        self.assertIn("pin-route-unknown-permitted", last.text)
        first.text, last.text = last.text, first.text
        with self.assertRaisesRegex(ValueError, "marker"):
            wait_contracts.verify_boundary_report(suite, report, "current")


    def test_dependency_classpath_comes_from_one_current_complete_replay_report(self):
        report = complete_report("ExecutionDependenciesTest")
        properties = report.find("properties")
        ET.SubElement(properties, "property", name="surefire.test.class.path", value=os.pathsep.join(("one", "two")))

        def read(candidate, run="current"):
            with tempfile.TemporaryDirectory() as work:
                path = Path(work) / "dependencies.xml"
                ET.ElementTree(candidate).write(path)
                return wait_contracts.resolved_jars(path, run)

        self.assertEqual(["one", "two"], read(report))
        for defect in ("unrelated", "duplicate stamp", "duplicate classpath", "blank stamp", "partial", "skipped"):
            candidate = copy.deepcopy(report)
            props = candidate.find("properties")
            run = "current"
            if defect == "unrelated":
                candidate.set("name", "AnotherSuite")
            elif defect == "duplicate stamp":
                props.append(copy.deepcopy(props.find("property[@name='execution.replayRun']")))
            elif defect == "duplicate classpath":
                props.append(copy.deepcopy(props.find("property[@name='surefire.test.class.path']")))
            elif defect == "blank stamp":
                run = "   "
                props.find("property[@name='execution.replayRun']").set("value", run)
            elif defect == "partial":
                candidate.remove(candidate.find("testcase"))
            else:
                ET.SubElement(candidate.find("testcase"), "skipped")
            with self.subTest(defect=defect), self.assertRaises(ValueError):
                read(candidate, run)

    def test_every_registered_boundary_has_reviewed_methods_or_replays(self):
        replay_suites = {case.profile.suite for case in cases().values()} & wait_contracts.TEST_MODULES.keys()
        self.assertEqual(wait_contracts.TEST_MODULES.keys(), (METHODS.keys() | PROBE_HANDOFF.keys() | replay_suites))

    def test_complete_required_evidence_passes_for_every_boundary(self):
        for suite in wait_contracts.TEST_MODULES:
            with self.subTest(suite=suite):
                wait_contracts.verify_boundary_report(suite, complete_report(suite), "current")

    def test_each_required_case_or_replay_must_be_present(self):
        for suite in wait_contracts.TEST_MODULES:
            complete = complete_report(suite)
            for index, test in enumerate(complete.findall("testcase")):
                with self.subTest(suite=suite, case=test.get("name")), self.assertRaises(ValueError):
                    partial = copy.deepcopy(complete)
                    partial.remove(partial.findall("testcase")[index])
                    # Preserve a nonempty suite even when there was only one obligation.
                    ET.SubElement(partial, "testcase", name="unrelated", classname=qualified_class(suite))
                    wait_contracts.verify_boundary_report(suite, partial, "current")

    def test_an_ordinary_test_cannot_publish_a_scenario_marker(self):
        suite = "DaemonExecutionAdmissionTest"
        report = complete_report(suite)
        ET.SubElement(report.find("testcase"), "system-out").text = "SJM-REPLAY daemon-admission-shared"
        with self.assertRaisesRegex(ValueError, "unexpected replay"):
            wait_contracts.verify_boundary_report(suite, report, "current")

    def test_boundary_report_cannot_hide_a_duplicate_marker_or_a_failure(self):
        suite = "DaemonShutdownReplayTest"
        for defect in ("unassigned", "rerun", "summary"):
            with self.subTest(defect=defect), self.assertRaises(ValueError):
                report = complete_report(suite)
                if defect == "unassigned":
                    ET.SubElement(report, "system-out").text = report.findtext("testcase/system-out")
                elif defect == "rerun":
                    ET.SubElement(report.find("testcase"), "flakyFailure")
                else:
                    report.set("failures", "1")
                wait_contracts.verify_boundary_report(suite, report, "current")

    def test_passing_replay_marker_must_not_be_repeated_or_misattributed(self):
        suite = "MixedListenerReplayTest"
        for marker in ("SJM-REPLAY unknown", "SJM-REPLAY mixed-never-registered"):
            report = complete_report(suite)
            report.find("testcase/system-out").text = marker
            with self.subTest(marker=marker), self.assertRaises(ValueError):
                wait_contracts.verify_boundary_report(suite, report, "current")
        report = complete_report(suite)
        report.append(copy.deepcopy(report.find("testcase")))
        with self.assertRaises(ValueError):
            wait_contracts.verify_boundary_report(suite, report, "current")

    def test_skipped_or_failed_required_case_does_not_count_as_evidence(self):
        suite = "BatchTransportExecutorShutdownTest"
        for outcome in ("skipped", "failure", "error"):
            report = complete_report(suite)
            ET.SubElement(report.find("testcase"), outcome)
            with self.subTest(outcome=outcome), self.assertRaisesRegex(ValueError, "incomplete"):
                wait_contracts.verify_boundary_report(suite, report, "current")

    def test_complete_boundary_evidence_is_independent_of_selector_syntax(self):
        for suite in wait_contracts.TEST_MODULES:
            for selection in (suite, qualified_class(suite), None, "*Test", suite + ",!OtherTest",
                              suite + ",OtherTest#method", suite + "#*",
                              suite + "#" + "+".join(sorted(required_cases(suite)))):
                report = complete_report(suite)
                prop = report.find("properties/property[@name='test']")
                if selection is None:
                    report.find("properties").remove(prop)
                else:
                    prop.set("value", selection)
                with self.subTest(suite=suite, selection=selection):
                    wait_contracts.verify_boundary_report(suite, report, "current")

    def test_selectors_cannot_replace_missing_boundary_evidence(self):
        for suite in wait_contracts.TEST_MODULES:
            for selection in ("*Test", suite + ",!OtherTest", suite + ",OtherTest#method", suite + "#*"):
                report = complete_report(suite)
                report.remove(report.find("testcase"))
                ET.SubElement(report, "testcase", name="unrelated", classname=qualified_class(suite))
                report.find("properties/property[@name='test']").set("value", selection)
                with self.subTest(suite=suite, selection=selection), self.assertRaises(ValueError):
                    wait_contracts.verify_boundary_report(suite, report, "current")

    def test_unrelated_case_cannot_satisfy_any_registered_boundary(self):
        for suite in wait_contracts.TEST_MODULES:
            with self.subTest(suite=suite), self.assertRaises(ValueError):
                wait_contracts.verify_boundary_report(suite, report_for(suite), "current")

    def test_wrong_suite_identity_is_rejected(self):
        report = report_for("BatchTransportExecutorShutdownTest")
        report.set("name", "wrong.package.BatchTransportExecutorShutdownTest")
        with self.assertRaisesRegex(ValueError, "identity"):
            wait_contracts.verify_boundary_report("BatchTransportExecutorShutdownTest", report, "current")

    def test_wrong_case_identity_is_rejected(self):
        report = report_for("BatchTransportExecutorShutdownTest")
        report.find("testcase").set("classname", "wrong.package.BatchTransportExecutorShutdownTest")
        with self.assertRaisesRegex(ValueError, "identity"):
            wait_contracts.verify_boundary_report("BatchTransportExecutorShutdownTest", report, "current")

    def test_method_filtered_partial_evidence_is_rejected(self):
        suite = "BatchTransportExecutorShutdownTest"
        report = report_for(suite, selection=suite + "#unrelated")
        with self.assertRaisesRegex(ValueError, "handoff"):
            wait_contracts.verify_boundary_report(suite, report, "current")

    def test_missing_stale_and_blank_run_ids_are_rejected(self):
        suite = "BatchTransportExecutorShutdownTest"
        for run in (None, "", "old"):
            with self.subTest(run=run), self.assertRaisesRegex(ValueError, "stale"):
                wait_contracts.verify_boundary_report(suite, report_for(suite), run)
        report = report_for(suite)
        report.find("properties/property").set("value", "   ")
        with self.assertRaisesRegex(ValueError, "stale"):
            wait_contracts.verify_boundary_report(suite, report, "   ")

    def test_missing_or_duplicate_report_stamp_is_rejected(self):
        suite = "BatchTransportExecutorShutdownTest"
        for duplicate in (False, True):
            report = complete_report(suite)
            properties = report.find("properties")
            stamp = properties.find("property[@name='execution.replayRun']")
            if duplicate:
                properties.append(copy.deepcopy(stamp))
            else:
                properties.remove(stamp)
            with self.subTest(duplicate=duplicate), self.assertRaisesRegex(ValueError, "stale"):
                wait_contracts.verify_boundary_report(suite, report, "current")


@unittest.skipUnless(shutil.which("pwsh"), "PowerShell 7 is needed for the replay CLI")
class ReplayReportCliTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.folder = Path(work.name)
        self.fixtures = self.folder / "fixtures"
        self.reports = self.folder / "reports"
        self.fixtures.mkdir()
        self.reports.mkdir()
        (self.fixtures / "manifest.json").write_text('["worker-inline"]', encoding="utf-8")
        (self.fixtures / "worker-inline.json").write_text(
            json.dumps({"id": "worker-inline", "model": "SendRetry", "driver": "worker", "suite": "WorkerReleaseTest"}), encoding="utf-8")
        for suite in ("ExecutionScenarioTest", "WorkerReleaseTest"):
            report = report_for(suite, PARSER_CASES if suite == "ExecutionScenarioTest" else ("replay",))
            if suite == "WorkerReleaseTest":
                ET.SubElement(report.find("testcase"), "system-out").text = "SJM-REPLAY worker-inline\n"
            self.write_report(suite, report)

    def write_report(self, suite, report):
        ET.ElementTree(report).write(self.reports / ("TEST-org.simplejavamail.mailer.internal." + suite + ".xml"),
                                     encoding="utf-8")

    def invoke(self, *args):
        return subprocess.run([shutil.which("pwsh"), "-NoProfile", "-File",
                               str(Path(__file__).with_name("check-replays.ps1")),
                               "-Fixtures", str(self.fixtures), "-Reports", str(self.reports), *args],
                              text=True, capture_output=True, timeout=30)

    def daemon_reports(self):
        fixtures = self.folder / "cli-fixtures"
        reports = self.folder / "cli-reports"
        fixtures.mkdir()
        reports.mkdir()
        args = ("-IncludeCli", "-CliFixtures", str(fixtures), "-CliReports", str(reports), "-RunId", "current")
        package = "org.simplejavamail.internal.clisupport.daemon."
        name = "daemon-admission-shared"
        suite = "DaemonAdmissionReplayTest"
        (fixtures / "manifest.json").write_text(json.dumps([name]))
        (fixtures / f"{name}.json").write_text(json.dumps(dict(id=name, model="DaemonAdmission",
                                                    driver="daemon-admission", suite=suite)))
        parser = ("rejectsMalformedDocumentsBeforeStartingAnyCommand",
                  "onlyTheRegisteredDriverCanChooseItsInputsAndBounds", "oneHistoryMustExplainEveryCheckpoint")
        for owner, names in (("DaemonScenarioTest", parser), (suite, ("reply",))):
            report = report_for(owner, names)
            report.set("name", package + owner)
            for test in report.findall("testcase"):
                test.set("classname", package + owner)
            if owner == suite:
                ET.SubElement(report.find("testcase"), "system-out").text = "SJM-REPLAY " + name + "\n"
            path = reports / ("TEST-" + package + owner + ".xml")
            ET.ElementTree(report).write(path, encoding="utf-8")
        return args, fixtures, path

    def test_combined_requires_same_stamp_and_independent_report_ownership(self):
        args, fixtures, path = self.daemon_reports()
        result = self.invoke(*args)
        self.assertEqual(0, result.returncode, result.stderr)
        text = path.read_text()
        for bad in (text.replace("current", "old"), text.replace("daemon-admission-shared", "worker-inline"),
                    text.replace("DaemonAdmissionReplayTest", "WorkerReleaseTest"),
                    text.replace("internal.clisupport.daemon", "mailer.internal")):
            path.write_text(bad)
            self.assertNotEqual(0, self.invoke(*args).returncode)
        path.rename(self.reports / path.name)
        self.assertNotEqual(0, self.invoke(*args).returncode)
        self.assertEqual(0, self.invoke("-RunId", "current").returncode)

    def test_replay_report_requires_consistent_summary_and_marker_ownership(self):
        args, fixtures, path = self.daemon_reports()
        original = path.read_text()
        for bad in (original.replace("</testsuite>", "<system-out>SJM-REPLAY daemon-admission-shared</system-out></testsuite>"),
                    original.replace("<testsuite ", '<testsuite tests="4" '),
                    original.replace("<testsuite ", '<testsuite errors="1" '),
                    original.replace("</testcase>", "<rerunError/></testcase>")):
            path.write_text(bad)
            self.assertNotEqual(0, self.invoke(*args).returncode)
        path.write_text(original)
        path.rename(path.with_name("TEST-other.DaemonAdmissionReplayTest.xml"))
        self.assertNotEqual(0, self.invoke(*args).returncode)

    def test_a_second_output_block_cannot_repeat_a_replay_marker(self):
        report = report_for("WorkerReleaseTest")
        for _ in range(2):
            ET.SubElement(report.find("testcase"), "system-out").text = "SJM-REPLAY worker-inline\n"
        self.write_report("WorkerReleaseTest", report)
        self.assertNotEqual(0, self.invoke("-RunId", "current").returncode)

    def test_driver_controls_suite_and_module_before_report_lookup(self):
        args, fixtures, path = self.daemon_reports()
        file = fixtures / "daemon-admission-shared.json"
        original = file.read_text()
        for bad in (original.replace("DaemonAdmissionReplayTest", "DaemonShutdownReplayTest"),
                    original.replace("daemon-admission", "worker"), original.replace("DaemonAdmission", "SendRetry")):
            file.write_text(bad)
            self.assertNotEqual(0, self.invoke(*args, "-ListTests").returncode)
        file.write_text(original)
        (fixtures / "manifest.json").write_text('["worker-inline"]')
        file.rename(fixtures / "worker-inline.json")
        (fixtures / "worker-inline.json").write_text(original.replace("daemon-admission-shared", "worker-inline"))
        result = self.invoke(*args, "-ListTests")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("duplicate", result.stderr.lower())

    def test_list_tests_does_not_require_a_run_id_or_reports(self):
        shutil.rmtree(self.reports)
        result = self.invoke("-ListTests")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("ExecutionScenarioTest,WorkerReleaseTest", result.stdout.strip())

    def test_verification_requires_a_nonblank_run_id(self):
        for args in ((), ("-RunId", ""), ("-RunId", "   ")):
            with self.subTest(args=args):
                result = self.invoke(*args)
                self.assertNotEqual(0, result.returncode, result.stdout)
                self.assertIn("RunId", result.stderr)

    def test_current_run_passes_but_stale_or_missing_stamp_fails(self):
        result = self.invoke("-RunId", "current")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("Verified 1 named replays", result.stdout)
        self.assertNotEqual(0, self.invoke("-RunId", "old").returncode)
        report = report_for("ExecutionScenarioTest")
        report.remove(report.find("properties"))
        self.write_report("ExecutionScenarioTest", report)
        self.assertNotEqual(0, self.invoke("-RunId", "current").returncode)

    def test_method_filtered_partial_parser_evidence_is_rejected(self):
        self.write_report("ExecutionScenarioTest", report_for("ExecutionScenarioTest", selection="ExecutionScenarioTest#unrelated,WorkerReleaseTest"))
        result = self.invoke("-RunId", "current")
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn("parser", result.stderr)

    def test_complete_replay_evidence_is_independent_of_selector_syntax(self):
        for selection in ("*Test", "ExecutionScenarioTest,WorkerReleaseTest,!OtherTest",
                          "ExecutionScenarioTest,WorkerReleaseTest,OtherTest#method",
                          "ExecutionScenarioTest#*,WorkerReleaseTest#*",
                          "ExecutionScenarioTest#" + "+".join(PARSER_CASES) + ",WorkerReleaseTest"):
            for suite in ("ExecutionScenarioTest", "WorkerReleaseTest"):
                path = self.reports / ("TEST-org.simplejavamail.mailer.internal." + suite + ".xml")
                report = ET.parse(path).getroot()
                properties = report.find("properties")
                for prop in properties.findall("property[@name='test']"):
                    properties.remove(prop)
                ET.SubElement(properties, "property", name="test", value=selection)
                self.write_report(suite, report)
            result = self.invoke("-RunId", "current")
            with self.subTest(selection=selection):
                self.assertEqual(0, result.returncode, result.stderr)

    def test_each_parser_witness_must_be_present(self):
        for missing in PARSER_CASES:
            report = report_for("ExecutionScenarioTest", [name for name in PARSER_CASES if name != missing])
            self.write_report("ExecutionScenarioTest", report)
            result = self.invoke("-RunId", "current")
            with self.subTest(missing=missing):
                self.assertNotEqual(0, result.returncode, result.stdout)
                self.assertIn(missing, result.stderr)

    def test_unrelated_parser_case_is_not_evidence(self):
        self.write_report("ExecutionScenarioTest", report_for("ExecutionScenarioTest"))
        result = self.invoke("-RunId", "current")
        self.assertNotEqual(0, result.returncode, result.stdout)
        self.assertIn("parser", result.stderr)

    def test_parser_witnesses_need_unique_names_and_passing_outcomes(self):
        for defect in ("duplicate", "missing-name", "failure", "error", "skipped", "wrong-class"):
            report = report_for("ExecutionScenarioTest", PARSER_CASES)
            testcase = report.find("testcase")
            if defect == "duplicate":
                report.append(copy.deepcopy(testcase))
            elif defect == "missing-name":
                ET.SubElement(report, "testcase", classname=qualified_class("ExecutionScenarioTest"))
            elif defect == "wrong-class":
                testcase.set("classname", "wrong.class.Name")
            else:
                ET.SubElement(testcase, defect)
            self.write_report("ExecutionScenarioTest", report)
            result = self.invoke("-RunId", "current")
            with self.subTest(defect=defect):
                self.assertNotEqual(0, result.returncode, result.stdout)

    def test_wrong_package_with_the_right_simple_name_is_rejected(self):
        report = report_for("WorkerReleaseTest")
        report.set("name", "wrong.package.WorkerReleaseTest")
        report.find("testcase").set("classname", "wrong.package.WorkerReleaseTest")
        ET.SubElement(report.find("testcase"), "system-out").text = "SJM-REPLAY worker-inline"
        self.write_report("WorkerReleaseTest", report)
        self.assertNotEqual(0, self.invoke("-RunId", "current").returncode)

    def test_duplicate_run_stamp_is_rejected(self):
        report = report_for("ExecutionScenarioTest")
        properties = report.find("properties")
        properties.append(copy.deepcopy(properties.find("property")))
        self.write_report("ExecutionScenarioTest", report)
        self.assertNotEqual(0, self.invoke("-RunId", "current").returncode)


if __name__ == "__main__":
    unittest.main()
