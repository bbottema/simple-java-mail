"""Registry replay controls preserve the exact entry and the cleanup boundary."""
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

from check import check, checker
from daemon_registry_cases import cases, inputs_from_trace
from execution_trace import Trace
from scenario_model import histories


class RegistryTest(unittest.TestCase):
    def run_scan(self, order, projection):
        case = next(case for case in cases() if case.id == "registry-blocked")
        steps = [(action, None) for action in order[:-1]] + [(order[-1], projection)]
        profile = replace(case.profile, actions={"scan": ("admission", steps)})
        with tempfile.TemporaryDirectory() as work:
            return histories(checker(None), replace(case, inputs="scan", profile=profile), Path(work))

    def test_failed_factory_can_return_a_slot_after_enumeration(self):
        for race in (["Fail", "Search", "CheckNext"], ["Search", "Fail", "CheckNext"],
                     ["Search", "CheckNext", "Fail"]):
            with self.subTest(race=race):
                order = ['Register("A")', 'Register("B")', 'Construct("B")', 'Acquire("B")',
                         'Snapshot', *race, 'Reserve', 'Publish', 'Construct("C")', 'Acquire("C")']
                projected = r'IF active = lookup /\ lookup = {"B", "C"} /\ slots = 0 THEN "both" ELSE "lost"'
                self.assertEqual(self.run_scan(order, projected), [["both"]])

    def test_failure_does_not_finish_the_join_before_its_peer(self):
        with tempfile.TemporaryDirectory() as work:
            trace = check(checker(None), "DaemonMailerRegistry", "EarlyFailure", Path(work))
            self.assertEqual(trace.actions[-1], "FailClose")
            self.assertEqual(trace.states[-1]["frozen"], ["A", "B"])
            self.assertEqual(trace.states[-1]["completed"], ["B"])
            self.assertEqual(trace.states[-1]["owned"], ["A"])
            self.assertNotIn("A", trace.states[-1]["made"])

    def test_interrupted_capacity_close_can_release_the_creation_monitor_before_cleanup(self):
        for victim in ("A", "B"):
            order = ['Register("A")', 'Construct("A")', 'Register("B")', 'Construct("B")', 'Snapshot']
            order += ['Search'] if victim == "A" else ['Acquire("A")', 'Search', 'CheckNext']
            order += [f'Start("{victim}")', f'Interrupt("{victim}")', 'Reserve', 'Publish', 'Construct("C")']
            retained = (r'IF slots = 0 /\ frozen = {"A", "B", "C"} /\ completed = {} '
                        r'/\ lookup = frozen \ {"' + victim + r'"} THEN "retained" ELSE "lost"')
            with self.subTest(victim=victim):
                self.assertEqual(self.run_scan(order + ["Freeze"], retained), [["retained"]])

    def test_capacity_scan_rechecks_both_entries(self):
        with tempfile.TemporaryDirectory() as work:
            jar = checker(None)
            fallback = check(jar, "DaemonMailerRegistry", "FallbackReach", Path(work))
            self.assertEqual(fallback.actions[-4:], ["Snapshot", "Acquire A", "Search", "CheckNext"])
            self.assertEqual(fallback.states[-1]["lookup"], ["A"])
            self.assertEqual(fallback.states[-1]["active"], ["A"])
            skipped = check(jar, "DaemonMailerRegistry", "Skip", Path(work))
            self.assertEqual(skipped.actions[-1], "Search")
            self.assertEqual(skipped.states[-1]["scan"], "refused")
            self.assertIn("B", skipped.states[-1]["made"])
            self.assertNotIn("B", skipped.states[-1]["active"])

    def test_intervening_lease_can_also_protect_the_second_candidate(self):
        # A releases after the first check. B gains a lease before its own
        # check. This pass cannot retire B or rewind to the newly idle A.
        order = ['Register("A")', 'Construct("A")', 'Register("B")', 'Construct("B")',
                 'Snapshot', 'Acquire("A")', 'Search', 'Release("A")', 'Acquire("B")']
        self.assertEqual(self.run_scan(order + ["CheckNext", "Reserve"], "scan"), [["refused"]])

    def test_ownership_faults_identify_the_lost_generation(self):
        with tempfile.TemporaryDirectory() as work:
            jar = checker(None)
            omitted = check(jar, "DaemonMailerRegistry", "Forget", Path(work))
            self.assertEqual(omitted.actions[-1], "Freeze")
            self.assertEqual(omitted.states[-1]["owned"], ["A"])
            self.assertEqual(omitted.states[-1]["frozen"], [])
            replaced = check(jar, "DaemonMailerRegistry", "Replacement", Path(work))
            self.assertEqual(replaced.actions[-1], "Finish A")
            self.assertEqual(replaced.states[-1]["active"], ["R"])
            self.assertEqual(replaced.states[-1]["started"], ["A", "R"])

    def test_force_precedes_factory_answer(self):
        late = next(case for case in cases() if case.id == "registry-late")
        for actions in (["Register A", "Freeze", "Construct A", "Force A"],
                        ["Register A", "Freeze", "Force A", "Fail"],
                        ["Register A", "Freeze", "Force A", "Construct R"]):
            with self.subTest(actions=actions), self.assertRaises(ValueError):
                inputs_from_trace(late, Trace([], actions, None))

    def test_old_cleanup_on_both_sides_of_freeze(self):
        catalog = {case.id: case for case in cases()}
        with tempfile.TemporaryDirectory() as work:
            for name, old, outcome in [("interrupted", "waiting", "interrupted"), ("replaced", "done", "clean")]:
                case = catalog["registry-" + name]
                with self.subTest(case=name):
                    rows = histories(checker(None), case, Path(work))
                    self.assertEqual(len(rows), 1)
                    observed = dict(zip(case.checkpoints, rows[0], strict=True))
                    self.assertEqual(observed["shutdown"], old)
                    self.assertEqual(observed["drain"], outcome)
                    self.assertEqual(observed["closes"], "both")
