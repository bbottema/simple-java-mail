"""Run one of ADR 0047's independent checks and publish only its verification evidence."""

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import time
import uuid
import xml.etree.ElementTree as ET


TOOLS = Path("tools/mail-execution")
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / TOOLS))

PYTHON = [sys.executable, "-B", "-u"]
REPLAYS = ["pwsh", "-NoProfile", "-NonInteractive", "-File", str(TOOLS / "check-replays.ps1"), "-IncludeCli"]
WAITS = [*PYTHON, str(TOOLS / "wait_contracts.py"), "--include-cli"]
DEPENDENCIES = Path("modules/simple-java-mail/target/surefire-reports/"
                    "TEST-org.simplejavamail.mailer.internal.ExecutionDependenciesTest.xml")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def check_unittest(output):
    match = re.search(r"^Ran ([1-9]\d*) tests? in .+\s+OK\s*\Z", output, re.MULTILINE)
    require(match, "Missing, empty or skipped tooling tests")
    return int(match[1])


def check_inventory(output, expected, mode):
    pattern = (r"^(\S+) \[(?:checked|expected failure|witness)\] " if mode == "models"
               else r"^(\S+): [1-9]\d* complete histories$")
    actual = Counter(re.findall(pattern, output, re.MULTILINE))
    require(expected and actual == Counter(expected),
            f"Incomplete {mode}: {sorted(set(expected) ^ actual.keys())}, "
            f"repeated: {sorted(key for key, count in actual.items() if count > 1)}")
    return len(actual)


def selection(replays, boundaries):
    selected = {}
    for source in (replays, boundaries):
        require(re.fullmatch(r"\w+(,\w+)*", source.strip()), "Empty or malformed Java selection")
        selected.update(dict.fromkeys(source.strip().split(",")))
    # This additional suite witnesses the main module's separate fresh JVM execution.
    selected["ModuleLoaderTest"] = None
    return list(selected)


def check_executions(output):
    executions = re.findall(r"surefire(?:-plugin)?:[\d.]+:test \(([\w-]+)\) @ ([\w-]+)", output)
    for module, extra in (("simple-java-mail", "fresh-parent-jvm"), ("cli-module", "cli-process-pressure")):
        for name in ("default-test", extra):
            require((name, module) in executions, f"Missing Surefire execution {module}/{name}")
    return executions


def angus_identity(report):
    properties = ET.parse(report).findall("properties/property[@name='surefire.test.class.path']")
    require(len(properties) == 1, "Missing or ambiguous Surefire classpath")
    jars = [Path(p) for p in properties[0].get("value", "").split(os.pathsep)]
    matches = [jar for jar in jars if re.fullmatch(r"angus-mail-\d.*\.jar", jar.name)]
    require(len(matches) == 1, "Missing or ambiguous Angus dependency")
    jar = matches[0]
    return {"file": jar.name, "sha256": hashlib.sha256(jar.read_bytes()).hexdigest()}


def case_name(case):
    name = case.get("name", "")
    method = re.match(r"\w+", name)
    index = re.search(r"\[\d+\]$", name)
    return (method[0] if method else "case") + (index[0] if index else "")


def report_failure(row, case, suite):
    # Keep a navigation hint for the maintainer, never the assertion values or the provider's reply.
    tag = "error" if case.find("error") is not None else "failure"
    failure = ET.SubElement(row, tag)
    source = re.escape(suite) + r"\.java"
    for problem in case:
        if problem.tag in ("failure", "error", "flakyFailure", "flakyError", "rerunFailure", "rerunError"):
            location = re.search(rf"\(({source}:\d+)\)", problem.text or "")
            if location:
                failure.set("message", location[1])
                break
    return tag


def sanitized_report(suite, destination):
    """Keep method names, timings and outcomes. Omit JVM properties, parameters, messages and output."""
    from wait_contracts import passed_or_unavailable

    identity = suite.get("name")
    name = identity.rsplit(".", 1)[-1]
    result = ET.Element("testsuite", name=identity, time=suite.get("time", "0"))
    counts = dict(tests=0, failures=0, errors=0, skipped=0)
    valid = True
    for case in suite.findall("testcase"):
        counts["tests"] += 1
        row = ET.SubElement(result, "testcase", classname=identity, time=case.get("time", "0"), name=case_name(case))
        passed = passed_or_unavailable(name, case)
        if case.find("skipped") is not None:
            counts["skipped"] += 1
            ET.SubElement(row, "skipped")
        elif not passed:
            counts[report_failure(row, case, name) + "s"] += 1
        valid = valid and passed and case.get("classname") == identity
    for key, value in counts.items():
        result.set(key, str(value))
        valid = valid and suite.get(key, str(value)) == str(value)
    ET.ElementTree(result).write(destination, encoding="utf-8", xml_declaration=True)
    return valid and counts["tests"] > 0, counts


def collect_reports(modules, destination, selected, run_id):
    """Retain the completed suites even if Maven failed partway through the reactor."""
    destination.mkdir(parents=True, exist_ok=True)
    missing = set(selected)
    problems = []
    counts = Counter()
    for path in modules.glob("*/target/surefire-reports/TEST-*.xml"):
        name = path.stem.rsplit(".", 1)[-1]
        if name not in selected:
            continue
        try:
            suite = ET.parse(path).getroot()
            stamps = suite.findall("properties/property[@name='execution.replayRun']")
            require(len(stamps) == 1 and stamps[0].get("value") == run_id, "stale report")
            identity = suite.get("name", "")
            require(name in missing and suite.tag == "testsuite" and path.stem == "TEST-" + identity
                    and re.fullmatch(r"org\.simplejavamail\.[\w.$]+", identity), "wrong or repeated suite")
            if name == "ModuleLoaderTest":
                require(path.relative_to(modules).parts[0] == "simple-java-mail"
                        and identity == "org.simplejavamail.internal.moduleloader.ModuleLoaderTest",
                        "wrong fresh-parent suite")
            missing.remove(name)
            valid, totals = sanitized_report(suite, destination / path.name)
            counts.update(totals)
            require(valid, "failed, empty, inconsistent or unexpectedly skipped cases")
        except (ET.ParseError, ValueError) as error:
            problems.append(f"{name}: {error}")
    if missing:
        problems.append(f"Missing reports: {sorted(missing)}")
    require(selected and not problems, "Invalid Java results. " + " / ".join(problems))
    return dict(counts, suites=len(selected))


class Job:
    def __init__(self, mode, output):
        self.mode = mode
        self.output = output
        workflow = os.getenv("CIRCLE_WORKFLOW_ID")
        self.result = {
            "check": mode, "revision": os.getenv("CIRCLE_SHA1"), "branch": os.getenv("CIRCLE_BRANCH"),
            "workflow": f"https://app.circleci.com/pipelines/workflows/{workflow}" if workflow else None,
            "job": os.getenv("CIRCLE_BUILD_URL"), "tools": {"python": platform.python_version()},
            "commands": [], "status": "incomplete",
        }

    def save(self):
        (self.output / "result.json").write_text(json.dumps(self.result, indent=2) + "\n", encoding="utf-8")

    def run(self):
        self.output.mkdir(parents=True, exist_ok=True)
        self.result["started"] = datetime.now(timezone.utc).isoformat()
        start = time.monotonic()
        self.save()
        try:
            self.verify()
            self.result["status"] = "passed"
            return 0
        except (OSError, ValueError, ET.ParseError, subprocess.CalledProcessError) as error:
            self.result["status"] = "failed"
            self.result["error"] = str(error)
            print(error, file=sys.stderr)
            return error.returncode if isinstance(error, subprocess.CalledProcessError) else 1
        finally:
            self.result["seconds"] = round(time.monotonic() - start, 3)
            self.save()

    def command(self, label, args):
        entry = {"step": label, "command": args}
        self.result["commands"].append(entry)
        start = time.monotonic()
        self.save()
        lines = []
        print(f"Running {label}", flush=True)
        try:
            with subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                  text=True, encoding="utf-8", errors="replace") as process:
                for line in process.stdout:
                    line = re.sub(r"\x1b\[[\d;]*m", "", line)
                    # Maven can print message bodies and provider conversations. Keep only build milestones.
                    if label == "maven" and not re.match(
                            r"\[INFO\] (?:--- (?:maven-)?surefire|Building |Tests run:|Total time:|BUILD )", line):
                        continue
                    print(line, end="", flush=True)
                    lines.append(line)
                entry["exit"] = process.wait()
            if entry["exit"]:
                raise subprocess.CalledProcessError(entry["exit"], args)
            return "".join(lines).strip()
        except OSError as error:
            raise OSError(f"{args[0]}: {error}") from error
        finally:
            entry["seconds"] = round(time.monotonic() - start, 3)
            (self.output / f"{label}.log").write_text("".join(lines), encoding="utf-8")
            self.save()

    def verify(self):
        revision = self.command("checkout", ["git", "rev-parse", "HEAD"])
        self.result["checkout"] = revision
        require(revision and revision == os.environ.get("CIRCLE_SHA1", revision), "Wrong checkout revision")
        self.result["revision"] = revision
        self.check_tools()
        if self.mode == "java":
            self.java()
        else:
            self.specification()

    def check_tools(self):
        require(sys.version_info >= (3, 10), "Python 3.10 or later is required")
        tools = self.result["tools"]
        tools["git"] = self.command("git-version", ["git", "--version"])
        for tool in ("java", "javac", "javap"):
            version = self.command(tool + "-version", [tool, "-version"])
            require(re.search(r'^(?:(?:openjdk|java) version "|javac )?17\b', version, re.MULTILINE),
                    f"{tool} requires JDK 17")
            tools[tool] = version.splitlines()[0]
        if self.mode in ("models", "java"):
            tools["pwsh"] = self.command("pwsh-version", ["pwsh", "--version"])
            require(tools["pwsh"].startswith("PowerShell 7."), "PowerShell 7 is required")
        if self.mode == "java":
            version = self.command("maven-version", ["mvn", "-version"])
            require(re.search(r"Java version: 17\b", version), "Maven must use JDK 17")
            tools["maven"] = version.splitlines()[0]

    def specification(self):
        from check import CHECKS, VERSION, SHA256, checker
        from scenarios import cases

        self.result["tools"]["tlc"] = {"version": VERSION, "sha256": SHA256}
        # Fetch once before the tooling tests so an unavailable download produces a single failure.
        checker(None)
        command = [*PYTHON, str(TOOLS / "check.py")]
        if self.mode == "models":
            for label, directory in (("runner-tests", ".circleci"), ("tooling-tests", str(TOOLS))):
                output = self.command(label, [*PYTHON, "-m", "unittest", "discover", "-v", "-s", directory,
                                              "-p", "test_*.py"])
                self.result[label] = check_unittest(output)
            expected = {f"{model}-{case}" for model, names in CHECKS.items() for case in names}
        else:
            command.append("--verify-scenarios")
            expected = set(cases())
        with tempfile.TemporaryDirectory() as reports:
            try:
                output = self.command(self.mode, command + ["--reports", reports])
                self.result["verified"] = check_inventory(output, expected, self.mode)
            finally:
                shutil.make_archive(str(self.output / "tlc"), "zip", reports)

    def java(self):
        run_id = str(uuid.uuid4())
        self.result["runId"] = run_id
        selected = selection(self.command("replay-selection", REPLAYS + ["-ListTests"]),
                             self.command("boundary-selection", WAITS + ["--list-tests"]))
        command = ["mvn", "-B", "-ntp", "-pl", "modules/cli-module", "-am", "-Pparallel-cli-tests", "verify",
                   "-Dtest=" + ",".join(selected), "-Dexecution.replayRun=" + run_id,
                   "-Dsurefire.failIfNoSpecifiedTests=false", "-Dconfiguration.contract.skip=true",
                   "-Dlicense.skip=true", "-Dtest.forkCount=3", "-Dcli.test.forkCount=2"]
        try:
            log = self.command("maven", command)
        finally:
            try:
                self.result["junit"] = collect_reports(Path("modules"), self.output / "junit", selected, run_id)
            except (ValueError, OSError) as error:
                self.result["reportError"] = str(error)
                print(error, file=sys.stderr)
        require("junit" in self.result, self.result.get("reportError"))
        self.result["executions"] = check_executions(log)
        self.result["angus"] = angus_identity(DEPENDENCIES)
        self.result["replays"] = self.command("replays", REPLAYS + ["-RunId", run_id])
        self.result["boundaries"] = self.command("boundaries", WAITS + ["--report", str(DEPENDENCIES),
                                                                         "--run-id", run_id])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("models", "scenarios", "java"))
    mode = parser.parse_args().mode
    sys.exit(Job(mode, Path("target/mail-execution") / mode).run())
