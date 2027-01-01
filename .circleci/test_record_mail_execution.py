"""Exercise the CI verdict with disposable reports and commands."""

import importlib.util
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import xml.etree.ElementTree as ET


spec = importlib.util.spec_from_file_location("runner", Path(__file__).with_name("record-mail-execution.py"))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class JobTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.output = Path(temporary.name) / "evidence"
        self.job = runner.Job("models", self.output)

    def result(self):
        return json.loads((self.output / "result.json").read_text(encoding="utf-8"))

    def test_a_missing_tool_leaves_a_failed_summary(self):
        with patch.object(self.job, "verify", lambda: self.job.command("missing", ["no-such-sjm-tool"])):
            self.assertNotEqual(0, self.job.run())
        self.assertEqual("failed", self.result()["status"])
        self.assertIn("no-such-sjm-tool", self.result()["error"])

    def test_a_command_cannot_hide_its_failure_behind_a_success_message(self):
        command = [sys.executable, "-c", "print('OK'); raise SystemExit(7)"]
        with patch.object(self.job, "verify", lambda: self.job.command("models", command)):
            self.assertEqual(7, self.job.run())
        result = self.result()
        self.assertEqual("failed", result["status"])
        self.assertEqual(7, result["commands"][0]["exit"])
        self.assertGreaterEqual(result["commands"][0]["seconds"], 0)
        self.assertIn("OK", (self.output / "models.log").read_text(encoding="utf-8"))

    def test_the_job_checks_the_checkout_against_circleci_before_running(self):
        with patch.dict(os.environ, {"CIRCLE_SHA1": "a" * 40}), patch.object(self.job, "command", return_value="b" * 40):
            self.assertNotEqual(0, self.job.run())
        self.assertIn("revision", self.result()["error"])

    def test_a_tooling_suite_must_run_without_skips(self):
        runner.check_unittest("Ran 2 tests in 0.1s\n\nOK\n")
        for result in ("", "Ran 0 tests in 0s\nOK", "Ran 8 tests in 1.0s\nOK (skipped=1)"):
            with self.subTest(result=result), self.assertRaises(ValueError):
                runner.check_unittest(result)

    def test_the_job_needs_a_result_for_each_model_or_scenario(self):
        runner.check_inventory("A [checked] ok\nB [witness] reached", {"A", "B"}, "models")
        for mode, output in (("models", "A [checked] ok"), ("scenarios", "A: 1 complete histories"),
                             ("scenarios", "A: 1 complete histories\nA: 1 complete histories")):
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                runner.check_inventory(output, {"A", "B"}, mode)

    def test_a_maven_selection_requires_both_inventories(self):
        self.assertEqual(["A", "B", "C", "ModuleLoaderTest"], runner.selection("A,B", "B,C"))
        for first, second in [("", "B"), ("A", " "), ("A,", "B"), ("A", "B\nwarning")]:
            with self.subTest(first=first, second=second), self.assertRaises(ValueError):
                runner.selection(first, second)

    def test_a_missing_surefire_execution_is_a_failure(self):
        with self.assertRaisesRegex(ValueError, "fresh-parent-jvm"):
            runner.check_executions("--- surefire:3.6.0:test (default-test) @ simple-java-mail ---")


class ReportTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.folder = self.root / "simple-java-mail/target/surefire-reports"
        self.folder.mkdir(parents=True)
        self.output = self.root / "sanitized"
        self.suite = "org.simplejavamail.internal.moduleloader.ModuleLoaderTest"

    def report(self, run="current", outcome=""):
        path = self.folder / f"TEST-{self.suite}.xml"
        path.write_text(f"""<testsuite name="{self.suite}" tests="1" time="0.5">
          <properties><property name="execution.replayRun" value="{run}"/>
            <property name="private" value="sensitive"/></properties>
          <testcase classname="{self.suite}" name="checksLoading" time="0.1">
            {outcome}<system-out>sensitive</system-out>
          </testcase><system-err>sensitive</system-err></testsuite>""", encoding="utf-8")

    def collect(self):
        return runner.collect_reports(self.root, self.output, ["ModuleLoaderTest"], "current")

    def test_a_missing_or_stale_fresh_parent_report_cannot_fill_the_gap(self):
        with self.assertRaisesRegex(ValueError, "ModuleLoaderTest"):
            self.collect()
        self.report(run="old")
        with self.assertRaisesRegex(ValueError, "ModuleLoaderTest"):
            self.collect()

    def test_unexpected_skips_and_failures_leave_only_sanitized_evidence(self):
        for tag in ("skipped", "failure", "error", "flakyFailure"):
            self.report(outcome=f'<{tag} message="sensitive">sensitive</{tag}>')
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "ModuleLoaderTest"):
                self.collect()
            xml, = self.output.glob("*.xml")
            self.assertNotIn("sensitive", xml.read_text(encoding="utf-8"))
            self.assertIsNotNone(ET.parse(xml).find("testcase/*"))

    def test_passing_report_keeps_test_identity_without_properties_or_output(self):
        self.report()
        self.assertEqual(1, self.collect()["tests"])
        xml, = self.output.glob("*.xml")
        self.assertNotIn("sensitive", xml.read_text(encoding="utf-8"))
        self.assertEqual("checksLoading", ET.parse(xml).find("testcase").get("name"))

    def test_the_failing_invocation_and_test_line_survive_without_the_exception_text(self):
        self.report(outcome=f'<failure message="sensitive">sensitive\n'
                            f'  at {self.suite}.checksLoading(ModuleLoaderTest.java:82)\n'
                            f'  at other.App.run(App.java:20)</failure>')
        raw, = self.folder.glob("*.xml")
        raw.write_text(raw.read_text().replace('name="checksLoading"', 'name="checksLoading(String)[4]"'))
        with self.assertRaisesRegex(ValueError, "ModuleLoaderTest"):
            self.collect()
        xml, = self.output.glob("*.xml")
        case = ET.parse(xml).find("testcase")
        self.assertEqual("checksLoading[4]", case.get("name"))
        self.assertEqual("ModuleLoaderTest.java:82", case.find("failure").get("message"))
        self.assertNotIn("sensitive", xml.read_text())
        self.assertNotIn("App.java", xml.read_text())

    def test_snapshot_identity_is_taken_from_the_actual_jar(self):
        jar = self.root / "angus-mail-2.1.0-SNAPSHOT.jar"
        jar.write_bytes(b"first")
        report = self.root / "dependencies.xml"
        report.write_text(f"""<testsuite><properties>
            <property name="surefire.test.class.path" value="{jar}"/>
            </properties></testsuite>""", encoding="utf-8")
        first = runner.angus_identity(report)
        jar.write_bytes(b"second")
        self.assertEqual(jar.name, first["file"])
        self.assertNotEqual(first["sha256"], runner.angus_identity(report)["sha256"])
