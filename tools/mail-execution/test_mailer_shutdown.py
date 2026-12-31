"""Distinguish the blocked callers and check both sides of Session retirement."""
import tempfile
import unittest
from pathlib import Path

import check
from scenario_model import histories
from scenarios import Case, Profile, Specification


class MailerShutdownTest(unittest.TestCase):
    def test_each_blocked_control_needs_its_own_wait(self):
        # A temporal failure alone cannot distinguish the two lock orders
        # or identify which callback has started waiting for itself.
        waits = {
            "Monitor": dict(owner="callback", held=True, phase="freezing", snapshot="live"),
            "Wait": dict(owner="external", held=True, phase="freezing", snapshot="live"),
            "Self": dict(hook="waiting"),
            "Pin": dict(reader="waiting", phase="running", admitted=False, held=False),
        }
        with tempfile.TemporaryDirectory() as tmp:
            for case, blocked in waits.items():
                with self.subTest(case=case):
                    trace = check.check(check.checker(None), "MailerShutdown", case, Path(tmp))
                    self.assertEqual("stutter", trace.loop["kind"])
                    last = trace.states[-1]
                    self.assertEqual(blocked, {key: last[key] for key in blocked})
                    if case == "Monitor":
                        self.assertIn(last["reader"], ("pinned", "refused"))

    def observe(self, checkpoints, steps):
        spec = Specification("MailerShutdown", ("MailerShutdown",), "Init", "vars", "[Advance]_vars",
                             "AdmissionSealed OneCleanup LaunchSettled MetadataKept")
        profile = Profile(spec, "current", {}, {"Fault": "none"}, "shutdown", "MailerShutdownTest",
                          ("callback", "external"), {"run": (checkpoints, steps)})
        case = Case("shutdown", "MailerShutdown-Progress", "MetadataKept", profile, "session", "run")
        with tempfile.TemporaryDirectory() as tmp:
            return histories(check.checker(None), case, Path(tmp))

    def test_pinned_reader_refuses_its_own_wait_but_can_initiate_shutdown(self):
        can_finish = 'IF ENABLED Finish THEN "ready" ELSE "held"'
        history = self.observe("guard before after", [
            ("Read", None), ("ReaderClose", "reader"), ('Claim("callback")', None),
            ("Freeze", None), ("Launch", None), ("ReturnCallback", None),
            ("Drain", can_finish), ("Copy", can_finish), ("Finish", None)])
        self.assertEqual([["refused", "held", "ready"]], history)

    def test_new_launch_can_overtake_old_followers_without_changing_their_outcome_or_the_snapshot(self):
        history = self.observe("prior settled metadata", [
            ('Claim("external")', None), ("ReturnCallback", None), ("Freeze", None),
            ('Reenter("join")', None), ("Reject", None), ("Retry", None),
            ("Launch", "first"), ("ReportFailure", None), ("Drain", None),
            ("Finish", "first"), ("Read", "reader")])
        self.assertEqual([["reporting", "rejected", "failure"], ["reporting", "rejected", "original"]], history)
