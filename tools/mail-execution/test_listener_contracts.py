"""Independent triggers for a current empty read, a late reply and two pool outcomes."""
import tempfile
import unittest
from pathlib import Path

import check
from scenario_model import histories
from scenarios import cases


class ListenerContractsTest(unittest.TestCase):
    def test_listener_controls_reach_the_competing_events(self):
        with tempfile.TemporaryDirectory() as tmp:
            jar, reports = check.checker(None), Path(tmp)
            self.assertIn("IgnoreEmpty", check.CHECKS["Dispatch"])
            trace = check.check(jar, "Dispatch", "IgnoreEmpty", reports)
            self.assertIsNone(trace.loop)
            # Any physical slot is legal. The same task must enter and report empty.
            slot = trace.actions[0].split()[-1]
            self.assertEqual([f"Schedule {slot}", f"Start {slot}", f"End {slot} True"], trace.actions)

            self.assertIn("ReleaseOther", check.CHECKS["PoolCheck"])
            trace = check.check(jar, "PoolCheck", "ReleaseOther", reports)
            self.assertIsNone(trace.loop)
            self.assertEqual(["Answer room", "Expire", "Claim"], trace.actions[:-1])
            self.assertIn(trace.actions[-1], {"Answer room", "Answer failed", "Answer full"})
            self.assertEqual("successor", trace.states[-2]["lookup"]["holder"])
            self.assertEqual("free", trace.states[-1]["lookup"]["holder"])

    def test_the_alarm_must_work_without_a_second_listener_resuming(self):
        self.assertIn("Silent", check.CHECKS["ListenerAlarm"])
        with tempfile.TemporaryDirectory() as tmp:
            trace = check.check(check.checker(None), "ListenerAlarm", "Silent", Path(tmp))
            self.assertEqual(["Tick"], trace.actions)
            self.assertEqual("stutter", trace.loop["kind"])
            self.assertFalse(trace.states[-1]["second"])

    def test_application_wake_during_the_final_check(self):
        # A handler that enters sees the new work. A failed check leaves it unread.
        catalogue = cases()
        answers = {"room": ["entered", "quiet"], "failure": ["skipped", "entered"]}
        with tempfile.TemporaryDirectory() as tmp:
            for answer, outcomes in answers.items():
                with self.subTest(answer=answer):
                    case = catalogue["pool-wake-" + answer]
                    self.assertEqual(f"inspect wake {answer} opening recover restart", case.inputs)
                    self.assertEqual([["checking", *outcomes, "quiet", "entered"]],
                                     histories(check.checker(None), case, Path(tmp)))
