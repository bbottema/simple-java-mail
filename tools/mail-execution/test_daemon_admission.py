"""Check the admission gate, execution owner and observer independently of reviewed histories."""
import tempfile
import unittest
from pathlib import Path

import check
from daemon_admission_cases import ADMISSION, cases, inputs_from_trace
from execution_trace import Trace
from scenario_model import histories
from scenarios import Case, Profile


class DaemonAdmissionTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jar = check.checker(None)

    def test_only_the_original_can_submit_and_stop_must_keep_it(self):
        for fault, step in (("Duplicate", "Admit 3"), ("Overwrite", "Stop")):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as output:
                trace = check.check(self.jar, "DaemonAdmission", fault, Path(output))
                self.assertEqual(step, trace.actions[-1])
                before, after = trace.states[-2:]
                self.assertTrue(before["owner"][0]["submitted"])
                self.assertEqual("pending", before["result"][0])
                if fault == "Duplicate":
                    self.assertFalse(before["owner"][2]["submitted"])
                    self.assertTrue(after["owner"][2]["submitted"])
                else:
                    self.assertEqual("refused", after["result"][0])

    def test_earlier_observer_must_read_the_saved_future_after_eviction(self):
        with tempfile.TemporaryDirectory() as output:
            trace = check.check(self.jar, "DaemonAdmission", "EvictedReach", Path(output))
        self.assertLess(trace.actions.index("Register 3"), trace.actions.index("Evict"))
        self.assertLess(trace.actions.index("Evict"), trace.actions.index("Reply 3"))
        self.assertEqual("success", trace.states[-1]["owner"][2]["reply"])
        self.assertEqual("ambiguous", trace.states[-1]["later"])

    def test_returning_a_place_cannot_skip_or_switch_the_observed_future(self):
        for fault, step in (("EarlyRelease", "Release 1"), ("CrossReply", "Reply 1"), ("ExpiredReply", "Reply 3")):
            with self.subTest(fault=fault), tempfile.TemporaryDirectory() as output:
                trace = check.check(self.jar, "DaemonAdmission", fault, Path(output))
                self.assertEqual(step, trace.actions[-1])
                before, after = trace.states[-2:]
                if fault == "EarlyRelease":
                    self.assertEqual("observing", before["owner"][0]["phase"])
                    self.assertEqual("closed", after["owner"][0]["phase"])
                    self.assertEqual("none", after["owner"][0]["reply"])
                    self.assertEqual(before["free"] + 1, after["free"])
                elif fault == "CrossReply":
                    # The categories match. The identities must still be distinct.
                    self.assertEqual(["success", "success"], before["result"])
                    self.assertEqual("first", before["owner"][0]["captured"])
                    self.assertEqual("second", after["owner"][0]["observed"])
                else:
                    self.assertLess(trace.actions.index("Register 3"), trace.actions.index("Expire"))
                    self.assertEqual("expired", before["retained"])
                    self.assertEqual("first", before["owner"][2]["captured"])
                    self.assertEqual("expired", after["owner"][2]["observed"])

    def test_queued_observer_outlives_the_tombstone(self):
        expired = next(case for case in cases() if case.id == "daemon-admission-expired")
        with tempfile.TemporaryDirectory() as output:
            rows = histories(self.jar, expired, Path(output))
        self.assertEqual(1, len(rows))
        observed = dict(zip(expired.checkpoints, rows[0], strict=True))
        self.assertEqual("ambiguous", observed["later"])
        self.assertEqual("expired", observed["retention"])
        self.assertEqual("success", observed["earlier"])
        self.assertEqual("one", observed["commands"])

    def test_different_owner_or_gate_crossing_is_not_a_trigger(self):
        shared = next(case for case in cases() if case.id == "daemon-admission-shared")
        for actions in (["Reserve 1", "Register 1", "Enqueue 1", "Admit 1", "Reserve 2",
                         "Register 2", "Enqueue 2", "Admit 2"],
                        ["Reserve 1", "Register 1", "Enqueue 1", "Admit 1", "Reserve 3",
                         "Register 3", "Stop", "Enqueue 3", "Admit 3"]):
            with self.subTest(actions=actions), self.assertRaises(ValueError):
                inputs_from_trace(shared, Trace([], actions, None))

    def observe(self, workers, steps):
        labels = " ".join(f"step{i}" for i, (_, projection) in enumerate(steps) if projection)
        profile = Profile(ADMISSION, "correct", {}, {"Slots": 2, "Workers": workers, "Fault": "none"},
                          "model-only", "DaemonAdmissionTest", (), {"run": (labels, steps)})
        case = Case("admission", "model-only", "AcceptedSurvives", profile, "accepted", "run")
        with tempfile.TemporaryDirectory() as output:
            return histories(self.jar, case, Path(output))

    def test_stop_cannot_split_transfer_and_late_frames_do_not_register(self):
        gate = 'IF ENABLED Stop THEN "open" ELSE "held"'
        steps = [("Reserve(1)", gate), ("Register(1)", gate), ("Enqueue(1)", gate),
                 ("Stop", "result[1]"), ("Reserve(3)", "owner[3].reply"),
                 ("Reserve(2)", "owner[2].reply"), ("UNCHANGED vars", "result[2]")]
        self.assertEqual([["held", "held", "open", "refused", "stopped", "stopped", "absent"]],
                         self.observe(1, steps))

    def test_worker_count_changes_the_wait_without_changing_acceptance(self):
        for workers, second in ((1, "waiting"), (2, "assigned")):
            with self.subTest(workers=workers):
                steps = [(f"{step}(1)", None) for step in ("Reserve", "Register", "Enqueue", "Admit", "Begin")]
                steps += [(f"{step}(2)", None) for step in ("Reserve", "Register", "Enqueue", "Admit")]
                steps += [("Stop", "job[2]"), ("Finish(1)", "result[1]"),
                          ("Begin(2)", "job[2]"), ("Finish(2)", "result[2]")]
                self.assertEqual([[second, "success", "running", "success"]], self.observe(workers, steps))
