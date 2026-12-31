"""Exercise the advisory report against real revisions, dirty trees and the Java parser."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("review_java.py").resolve()
MAIN = "modules/future module/src/main"
KNOWN = "modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendExecutor.java"


def source(root, path, text):
    dest = root / path
    dest.parent.mkdir(parents=True, exist_ok=True)
    dest.write_bytes(text.encode())
    return dest


class JavaReviewTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix="Java review ")
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.before = self.root / "dirty start"
        self.current = self.root / "work tree"
        for root in (self.before, self.current):
            source(root, KNOWN, "class MailSendExecutor {}\n")

    def review(self, *args, complete=True, **env):
        if not args:
            args = ("--baseline-tree", self.before)
        run = subprocess.run([sys.executable, "-B", SCRIPT, *args], cwd=self.current,
                             env={**os.environ, "TMPDIR": str(self.root), **env},
                             capture_output=True, text=True)
        self.assertEqual(0 if complete else 1, run.returncode, run.stderr)
        report = Path(run.stdout.strip())
        self.assertEqual(self.root.resolve(), report.resolve().parent.parent)
        self.out = report.parent
        text = report.read_text(encoding="utf-8")
        self.assertIn("**Complete**" if complete else "**Incomplete**", text)
        return text

    def test_revision_includes_commits_index_work_tree_and_untracked_sources(self):
        def git(*args):
            return subprocess.check_output(
                ["git", "-c", "user.email=fixture@example.invalid", "-c", "user.name=Fixture",
                 "-c", "commit.gpgSign=false", "-c", "core.autocrlf=false", *args], cwd=self.current).decode().strip()

        git("init", "--quiet")
        moved = source(self.current, MAIN + "/java9/Old.java", "class Old {}")
        git("add", ".")
        git("commit", "-qm", "reviewed")
        commit = git("rev-parse", "HEAD")
        moved.rename(moved.with_name("Moved.java"))
        source(self.current, MAIN + "/java/Committed.java", "class Committed {}")
        git("add", ".")
        git("commit", "-qm", "unreviewed")
        source(self.current, MAIN + "/Staged.java", "class Staged {}")
        git("add", ".")
        source(self.current, KNOWN, "class MailSendExecutor { void start() {} }")
        source(self.current, MAIN + "/MailSendExecutor.java", "class MailSendExecutor { public void retry() {} }")
        source(self.current, "modules/core-test-module/src/main/java/TestOnly.java", "invalid")
        source(self.current, "modules/other/src/test/java/TestOnly.java", "invalid")
        status = git("status", "--porcelain")
        text = self.review("--revision", "HEAD~1")
        self.assertEqual(status, git("status", "--porcelain"))
        self.assertIn(commit, text)
        self.assertIn("17.", text)
        self.assertIn("6 changed", text)
        self.assertIn("Deleted", text)
        self.assertIn("Added", text)
        self.assertNotIn("TestOnly", text)
        for name in ("java9/Old", "java9/Moved", "java/Committed", "Staged", "MailSendExecutor"):
            self.assertIn(f"{MAIN}/{name}.java", text.split("## Unmatched")[1])
        self.assertNotIn(KNOWN, text.split("## Unmatched")[1])
        self.assertIn("handoff", text)
        self.assertIn("wait-contracts.json", text)
        self.assertIn("MailSendStartupHandoffTest.java", text)
        self.assertIn("ExecutionDependenciesTest.java", text)

    def test_dirty_baseline_and_identical_inputs(self):
        for root in (self.before, self.current):
            source(root, MAIN + "/Untracked.java", "class Untracked {}")
        text = self.review()
        self.assertIn(str(self.before.resolve()), text)
        self.assertIn("0 changed", text)
        self.assertFalse(list(self.out.glob("*.diff")))

    def test_each_changed_declaration_reaches_its_diff_and_comments_keep_the_raw_edit(self):
        examples = {
            "Check": ("waitForRoom(); if (allowed()) send();", "if (allowed()) { waitForRoom(); send(); }"),
            "Release": ("send(); release();", "release(); send();"),
            "Lock": ("synchronized (owner) {}", "synchronized (peer) {}"),
            "Callback": ("release();", "later(() -> release());"),
            "Equivalent": ("release();", "finish(); } void finish() { release();"),
        }
        edits = {name: [f"class Outer {{ class {name} {{ void run() {{ {body} }} }} }}" for body in pair]
                 for name, pair in examples.items()}
        edits["Initial"] = ("class Initial { int n = 1; { n++; } { n *= 2; } }",
                            "class Initial { int n = 1; { n *= 2; } { n++; } }")
        edits["Help"] = ("/** CLI help */\r\nclass Help {}\r\n", "/** new help */\nclass Help {}\n")
        edits["Endings"] = ("class E {}\r\n", "class E {}\n")
        for name, (old, new) in edits.items():
            path = f"{MAIN}/{name}.java"
            source(self.before, path, old)
            source(self.current, path, new)
        text = self.review()
        self.assertIn("8 changed", text)
        self.assertIn("Raw only", text)
        self.assertIn("Line endings only", text)
        for suffix, names in (("raw", edits), ("declarations", edits.keys() - {"Help", "Endings"})):
            diffs = re.findall(r"\]\(([^)]+\." + suffix + r"\.diff)\)", text)
            self.assertEqual(len(names), len(diffs))
            patches = [(self.out / filename).read_bytes() for filename in diffs]
            for name in names:
                self.assertTrue(any(f"{MAIN}/{name}.java".encode() in diff for diff in patches), name)
        self.assertTrue(any(b"new help" in f.read_bytes() for f in self.out.glob("*.raw.diff")))
        text_diff, = self.out.glob("*.text.diff")
        self.assertIn(f"]({text_diff.name})", text)
        self.assertIn(b"+/** new help */", text_diff.read_bytes())
        self.assertNotIn(b"+class Help", text_diff.read_bytes())

    def test_missing_tree_revision_or_production_paths_cannot_claim_no_changes(self):
        for args in (("--baseline-tree", self.root / "missing"), ("--revision", "unknown"),
                     ("--baseline-tree", self.root)):
            with self.subTest(args=args):
                text = self.review(*args, complete=False)
                self.assertIn(str(args[1]), text)
                self.assertNotIn("0 changed", text)

    def test_parser_error_preserves_raw_edits_and_identifies_the_failing_side(self):
        source(self.before, MAIN + "/Bad.java", "class Bad {")
        source(self.current, MAIN + "/Bad.java", "class Bad {}")
        source(self.current, MAIN + "/New.java", "class New {")
        text = self.review(complete=False)
        self.assertIn("baseline", text)
        self.assertIn("current", text)
        self.assertIn("Bad.java", text)
        self.assertIn("New.java", text)
        self.assertEqual(2, len(list(self.out.glob("*.raw.diff"))))
        self.assertFalse(list(self.out.glob("*.declarations.diff")))

    def test_missing_jdk_preserves_the_manual_review_list(self):
        source(self.current, MAIN + "/Added.java", "class Added {}")
        text = self.review(complete=False, PATH="", JAVA_HOME="")
        self.assertIn("Added.java", text)
        self.assertIn("java", text)
        self.assertEqual(1, len(list(self.out.glob("*.raw.diff"))))

    def test_locked_sources_on_either_side_do_not_hide_other_edits_or_invent_moves(self):
        import review_java
        read = Path.read_bytes
        blocked = {self.before / MAIN / "LockedA.java", self.current / MAIN / "LockedB.java"}

        def refuse(path):
            if path in blocked:
                raise PermissionError(f"unreadable {path}")
            return read(path)

        for root in (self.before, self.current):
            for name in ("LockedA.java", "LockedB.java"):
                source(root, MAIN + "/" + name, "class Locked {}")
        source(self.current, MAIN + "/UnknownOwner.java", "class UnknownOwner {}")
        source(self.current, KNOWN, "class MailSendExecutor { void start() {} }")
        report = self.root / "report"
        report.mkdir()
        with patch.object(Path, "read_bytes", refuse):
            self.assertFalse(review_java.compare(self.current, self.before, None, report))
        text = (report / "REVIEW.md").read_text(encoding="utf-8")
        self.assertIn("LockedA.java", text)
        self.assertIn("LockedB.java", text)
        self.assertIn("**Incomplete**", text)
        self.assertIn(f"Added `{MAIN}/UnknownOwner.java`", text)
        self.assertIn(f"Edited `{KNOWN}`", text)
        self.assertNotIn("Deleted", text)
        self.assertEqual(2, len(list(report.glob("*.raw.diff"))))
        self.assertEqual(2, len(list(report.glob("*.declarations.diff"))))

    def test_malformed_wait_inventory_preserves_raw_edits_and_unmatched_files(self):
        import review_java
        import wait_contracts
        source(self.current, KNOWN, "class MailSendExecutor { void start() {} }")
        source(self.current, MAIN + "/UnknownOwner.java", "class UnknownOwner {}")
        for index, waits in enumerate(([], {}, {"turn": {"sources": None}})):
            with self.subTest(waits=waits), patch.object(wait_contracts, "read", return_value={"waits": waits}):
                report = self.root / str(index)
                report.mkdir()
                self.assertFalse(review_java.compare(self.current, self.before, None, report))
                text = (report / "REVIEW.md").read_text(encoding="utf-8")
                self.assertIn("**Incomplete**", text)
                self.assertIn("Cannot read the wait inventory", text)
                self.assertIn(KNOWN, text)
                self.assertIn("UnknownOwner.java", text)
                self.assertEqual(2, len(list(report.glob("*.raw.diff"))))

    def test_files_changing_during_parsing_invalidate_both_snapshots(self):
        import review_java
        def concurrent_edit(*args):
            source(self.current, MAIN + "/Late.java", "class Late {}")
            source(self.before, KNOWN, "class Replaced {}")
            return "test compiler"

        source(self.current, KNOWN, "class Changed {}")
        with patch.object(review_java, "parse", concurrent_edit):
            report = self.root / "report"
            report.mkdir()
            self.assertFalse(review_java.compare(self.current, self.before, None, report))
        text = (report / "REVIEW.md").read_text(encoding="utf-8")
        self.assertIn("**Incomplete**", text)
        self.assertIn("Late.java", text)
        self.assertIn(KNOWN, text)
