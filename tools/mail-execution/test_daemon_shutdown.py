"""Shutdown can fence a result while its owner or its network workers are still running."""
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

import check
import daemon_shutdown_cases as shutdown
from execution_trace import Trace
from scenario_model import histories


class DaemonShutdownTest(unittest.TestCase):
    def test_control_must_exercise_repeated_stop_after_elapsed_time(self):
        case = next(c for c in shutdown.cases() if c.source == "DaemonShutdown-Extended")
        valid = Trace([], ["AuthStop", "Tick", "AuthStop"], None)
        self.assertEqual(case.inputs.split(), shutdown.inputs_from_trace(case, valid))
        for order in ["AuthStop AuthStop Tick", "JvmShutdown Tick AuthStop"]:
            with self.subTest(order=order):
                with self.assertRaises(ValueError):
                    shutdown.inputs_from_trace(case, Trace([], order.split(), None))

    def test_duplicate_control_requires_response_loss_first(self):
        case = next(c for c in shutdown.cases() if c.source == "DaemonShutdown-Twice")
        with self.assertRaises(ValueError):
            shutdown.inputs_from_trace(case, Trace([], ["Observe", "Disconnect"], None))

    def assert_steps(self, checkpoints, steps, history):
        case = next(c for c in shutdown.cases() if c.source == "DaemonShutdown-Twice")
        profile = replace(case.profile, actions={"run": (checkpoints, steps)})
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual([history], histories(check.checker(None), replace(case, inputs="run", profile=profile), Path(tmp)))

    def test_success_between_budget_start_and_sealing_the_gate_survives_a_late_drain(self):
        steps = [(a, None) for a in "AuthStop Tick".split()]
        steps += [("Finish", "result"), ("Seal", None), ("Drain", "result")]
        self.assert_steps("known drained", steps, ["success", "success"])

    def test_ambiguity_survives_late_success_and_lock_outlives_network_timeout(self):
        actions = "Disconnect Observe QueueOriginal AuthStop Seal Tick Drain Freeze"
        steps = [(a, None) for a in actions.split()]
        steps += [("UNCHANGED vars", 'IF ENABLED Network THEN "early" ELSE "held"'),
                  ("Tick", None), ("Network", None), ("Close", None),
                  ("Finish", "result"), ("ReplyOriginal", None), ("ReplyRefused", "other"),
                  ("UNCHANGED vars", 'IF ENABLED Release THEN "early" ELSE "held"'),
                  ("ReplyObserver", None), ("UNCHANGED vars", 'IF ENABLED Release THEN "early" ELSE "held"'),
                  ("ControlReply", None), ("Release", "phase")]
        self.assert_steps("network original other observer control final", steps,
                          ["held", "ambiguous", "refused", "held", "held", "released"])
