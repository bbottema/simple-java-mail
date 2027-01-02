"""A broken specification must never count as a successful negative control."""
import hashlib
import io
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

import check
import obligations
from check import EXPECTED, ROOT, action_trace, check_result
from obligations import DIAGNOSTICS, verify_obligations, verify_profile
from scenarios import cases
from tlc_profiles import parse_profiles


def check_distinct_controls(profiles):
    """Two files can violate the same property. They must still exercise different inputs."""
    constraints = {
        "ReservationExpiry-Detached": {"CloseFirst"},
        "Routing-Forgotten": {"NoNewAuthenticationFailure"},
        "Routing-Stale": {"NoNewAuthenticationFailure"},
    }
    seen = {}
    for name, profile in parse_profiles(profiles).items():
        if name not in EXPECTED:
            continue
        model = name.partition("-")[0]
        if model in DIAGNOSTICS:
            verify_profile(name, profile)
        elif profile.action_constraints or profile.constraints != constraints.get(name, set()):
            raise ValueError(f"{name}: unreviewed restriction on exploration")
        key = (model, EXPECTED[name], profile.specification, profile.constants)
        if key in seen:
            raise ValueError(f"{seen[key]} and {name} exercise the same control")
        seen[key] = name


class PinnedCheckerTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.home = Path(temporary.name)
        archive = io.BytesIO()
        with zipfile.ZipFile(archive, "w") as package:
            package.writestr("extension/tools/tla2tools.jar", b"expected")
            package.writestr("extension/unused.js", b"unrelated")
        archive.seek(0)
        self.archive = archive

    def test_a_fresh_install_caches_only_the_verified_jar(self):
        with patch.object(Path, "home", return_value=self.home), \
                patch.object(check.urllib.request, "urlopen", return_value=self.archive) as fetch, \
                patch.object(check, "SHA256", hashlib.sha256(b"expected").hexdigest()):
            jar = check.checker(None)
            self.assertEqual(b"expected", jar.read_bytes())
            self.assertEqual(jar, check.checker(None))
            self.assertEqual([jar], [path for path in self.home.rglob("*") if path.is_file()])
            fetch.assert_called_once()
            jar.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "does not match"):
                check.checker(None)

    def test_a_different_jar_never_enters_the_cache(self):
        with patch.object(Path, "home", return_value=self.home), \
                patch.object(check.urllib.request, "urlopen", return_value=self.archive):
            with self.assertRaisesRegex(ValueError, "does not match"):
                check.checker(None)
            self.assertFalse(any(self.home.rglob("*.jar")))


class CheckerContract(unittest.TestCase):
    def assert_profiles(self, name, valid, invalid, error=None):
        # Parse variants together. Keep the verdict independent of which order the parser saw them in.
        variants = {index: text for index, text in enumerate(valid + invalid)}
        for index, profile in parse_profiles(variants).items():
            with self.subTest(profile=variants[index]):
                if index < len(valid):
                    verify_profile(name, profile)
                else:
                    with self.assertRaisesRegex(ValueError, error or name):
                        verify_profile(name, profile)

    def test_check_the_configuration_tlc_actually_reads(self):
        name = "ProbeCapture-Progress"
        capture = (ROOT / f"{name}.cfg").read_text(encoding="utf-8").strip()
        self.assert_profiles(name, [
            capture + "\n\\* CONSTRAINT Overlap\n",
            capture.replace("NoCycle NoReentry", "NoCycle(* names *)NoReentry"),
            capture.replace("FALSE\nINVARIANTS", "FALSE INVARIANTS"),
        ], [
            capture.replace("NoReentry", "(* removed (* temporary *) NoReentry *)"),
            capture + " CONSTRAINT Overlap",
            capture + "\nCONSTRAINTS Overlap",
            capture.replace("Guard = TRUE", "Guard = TRUE ACTION_CONSTRAINT IgnoreReturn"),
            capture.replace("Guard = TRUE", 'Guard = "TRUE"'),
            capture.replace("CHECK_DEADLOCK FALSE", ""),
        ])

    def test_unsupported_profiles_cannot_replace_an_ordinary_rule(self):
        name = "ProbeCapture-Progress"
        capture = (ROOT / f"{name}.cfg").read_text(encoding="utf-8")
        for extra in ("CONSTANT NoReentry <- NoCycle", "VIEW Partial", "CONSTANT Guard ="):
            with self.subTest(extra=extra), self.assertRaisesRegex(ValueError, name):
                parse_profiles({name: capture + "\n" + extra})

    def test_normal_profiles_must_cover_the_intended_execution_orders(self):
        allocator = "PooledDiagnostic-Allocator"
        original = (ROOT / f"{allocator}.cfg").read_text(encoding="utf-8")
        self.assert_profiles(allocator, [
            original.replace('Mode = "allocator"', 'Mode="allocator" (* eligible *)'),
        ], [
            original.replace('"allocator"', '"reserved"'),
            original.replace('"guard"', '"leaseOnly"'),
            original.replace("SPECIFICATION Check", "SPECIFICATION Other"),
        ])

    def test_worker_demand_and_queue_capacity_are_distinct_inputs(self):
        names = {
            "ExecutionDependencies-Guarded": "ExecutionDependencies-BorrowedAsync",
            "SharedClose-Sync": "SharedClose-Callbacks",
            "PoolCallbackJoin-Publication": "PoolCallbackJoin-PublicationAsync",
            "WorkerReplacement-Direct": "WorkerReplacement-Safety",
            "ReservationExpiry-Safety": "ReservationExpiry-Callback",
            "Admission-Safety": "Admission-Progress",
        }
        pairs = {key: (ROOT / f"{key}.cfg").read_text(encoding="utf-8")
                 for key in set(names) | set(names.values())}
        profiles = parse_profiles(pairs)
        for name, substitute in names.items():
            with self.subTest(name=name):
                verify_profile(name, profiles[name])
                with self.assertRaisesRegex(ValueError, name):
                    verify_profile(name, profiles[substitute])

    def test_ordinary_input_review_keeps_the_bound_and_assertion_kinds(self):
        name = "WorkerReplacement-Direct"
        direct = (ROOT / f"{name}.cfg").read_text(encoding="utf-8")
        self.assert_profiles(name, [
            direct, direct + "\n\\* QueueSize = 1", direct + "\nINVARIANT ReplacementAvailable",
            direct.replace("NoStrandedTurn SoleOwner", "SoleOwner NoStrandedTurn"),
        ], [
            direct.replace("QueueSize = 0", "QueueSize = 1"),
            direct.replace("QueueSize = 0", 'QueueSize = "0"'),
            direct.replace("CONSTANT QueueSize = 0", ""),
            direct.replace("SoleOwner", "") + "\nPROPERTY SoleOwner",
            direct.replace("PROPERTY WorkerEffects", "INVARIANT WorkerEffects"),
            direct + "\nCONSTRAINT FewerSteps",
            direct + "\nCHECK_DEADLOCK FALSE",
        ])

    def test_ordinary_profiles_keep_their_own_obligations(self):
        verify_obligations()

    def test_removing_the_last_promise_cannot_drop_an_ordinary_profile(self):
        remaining = tuple(p for p in obligations.PROMISES if p.model != "SessionClaim")
        with patch.object(obligations, "PROMISES", remaining), self.assertRaisesRegex(ValueError, "SessionClaim-Progress"):
            verify_obligations()

    def test_a_promise_needs_assertions_on_an_ordinary_profile(self):
        target = next(p for p in obligations.PROMISES if p.model == "SessionClaim")
        for changed in (target._replace(invariants="", properties=""), target._replace(profiles="Alias")):
            promises = tuple(changed if p is target else p for p in obligations.PROMISES)
            with self.subTest(changed=changed), patch.object(obligations, "PROMISES", promises):
                with self.assertRaisesRegex(ValueError, "SessionClaim"):
                    verify_obligations()

    def test_new_and_duplicate_ordinary_checks_require_review(self):
        for suffix in ("Additional", "Progress"):
            checks = check.CHECKS["SessionClaim"] + (suffix,)
            with self.subTest(suffix=suffix), patch.dict(check.CHECKS, SessionClaim=checks):
                with self.assertRaisesRegex(ValueError, "SessionClaim-" + suffix):
                    verify_obligations()

    def test_ordinary_profiles_need_input_review_even_if_their_rules_still_match(self):
        with patch.dict(obligations.ORDINARY):
            del obligations.ORDINARY["SessionClaim-Progress"]
            with self.assertRaisesRegex(ValueError, "SessionClaim-Progress"):
                verify_obligations()

    def test_probe_replays_apply_the_same_safety_rules_before_comparing_final_histories(self):
        progress = {"PinRoute": "Terminates", "CoreDemand": "Retires", "ProbeCapture": "Completes", "ProbeStartup": "SettledStartup", "ProbeHandoff": "SettledProbe"}
        ordinary = parse_profiles({model: (ROOT / f"{model}-Progress.cfg").read_text(encoding="utf-8")
                                   for model in progress})
        for case in cases().values():
            if case.model in ordinary:
                with self.subTest(case=case.id):
                    profile = ordinary[case.model]
                    spec = case.profile.spec
                    self.assertLessEqual(profile.invariants, set(spec.invariants.split()))
                    # The schedule is finite. Fair progress belongs to the unconstrained model.
                    self.assertLessEqual(profile.properties - {progress[case.model]}, set(spec.properties.split()))

    def test_routing_batch_and_rate_replays_keep_the_ordinary_safety_checks(self):
        # A finite caller schedule cannot establish that an eligible waiter eventually proceeds.
        profiles = {
            "Routing": ("Safety", set()),
            "RetainedScope": ("Safety", set()),
            "BatchSwitch": ("Safety", {"Settles"}),
            "BatchRetryJoin": ("Safety", {"Drains"}),
            "RatePoolJoin": ("Progress", {"Drains"}),
            "PoolTime": ("Bounded", {"ReturnLate"}),
            "RetainedPoolJoin": ("Progress", {"BothFinish"}),
        }
        ordinary = parse_profiles({model: (ROOT / f"{model}-{name}.cfg").read_text(encoding="utf-8")
                                   for model, (name, _) in profiles.items()})
        checked = set()
        for case in cases().values():
            if case.model in ordinary:
                with self.subTest(case=case.id):
                    checked.add(case.model)
                    profile = ordinary[case.model]
                    spec = case.profile.spec
                    self.assertLessEqual(profile.invariants, set(spec.invariants.split()))
                    self.assertEqual(profile.properties - profiles[case.model][1], set(spec.properties.split()))
        self.assertEqual(set(profiles), checked)

    def test_diagnostic_controls_keep_their_selectors_and_all_their_checks(self):
        examples = {
            "ProbeSetup-Raw": ('Fault = "raw"', 'Fault = "leak"'),
            "ProbeStartup-Invent": ('Fault = "invent"', 'Fault = "noRestore"'),
            "ProbeHandoff-EraseRetired": ('Fault = "eraseRetired"', 'Fault = "eraseInterrupted"'),
            "ProbeCapture-InsideGap": ('ExitFault = "gap"', 'ExitFault = "inner"'),
            "ProbeStartup-SupplyReach": ('Fault = "none"', 'Fault = "skipToken"'),
            "PooledDiagnostic-Spare": ('Mode = "spare"', 'Mode = "overlap"'),
        }
        inputs = {name: (ROOT / f"{name}.cfg").read_text(encoding="utf-8") for name in examples}
        variants = {}
        for name, (old, new) in examples.items():
            lines = inputs[name].strip().splitlines()
            variants[name, "reordered"] = "\n".join(lines[1:] + lines[:1])
            variants[name, "selector"] = inputs[name].replace(old, new)
            variants[name, "assertion"] = inputs[name].replace(EXPECTED[name], "AnotherRule")
            variants[name, "constraint"] = inputs[name] + "\nCONSTRAINT Narrow"
            variants[name, "action"] = inputs[name] + "\nACTION_CONSTRAINT Narrow"
        for (name, change), profile in parse_profiles(variants).items():
            with self.subTest(name=name, change=change):
                if change == "reordered":
                    verify_profile(name, profile)
                else:
                    with self.assertRaisesRegex(ValueError, name):
                        verify_profile(name, profile)

    def test_witness_cannot_lose_a_companion_assertion_or_change_its_restriction(self):
        name = "ProbeCapture-OverlapReach"
        original = (ROOT / f"{name}.cfg").read_text(encoding="utf-8")
        self.assert_profiles(name, [original.replace("NoReentry NoSuccessfulOverlap", "NoSuccessfulOverlap NoReentry")],
                             [original.replace("NoReentry ", ""), original.replace("CONSTRAINT Overlap", ""),
                              original.replace("CONSTRAINT Overlap", "CONSTRAINT AfterCopy")])

    def test_ordinary_probe_checks_cover_the_first_wrong_step(self):
        rules = {"CoreDemand": "OnlyNeeded AskWhenNeeded AskBeforeCommit FirstPermission FinalPermission ReserveWhenNeeded PublishWhenAllowed PreserveClaim ForegroundPublication FinalEntry",
                 "PinRoute": "Answered DecisionMatches ReceivedVerdict KeepVerdict PolicySelection",
                 "RouteActivation": "PreparedBeforeRegistration RetireBeforeRelease Exclusive RetireBeforeRestore BuiltRoute",
                 "ProbeSetup": "FirstRequest FixedOwner KeepDecision StopReason WaitForPeer DisposalAttempt ReleaseEvidence",
                 "ProbeStartup": "WorkerStep HealthyToken", "ProbeHandoff": "DestinationPending"}
        originals = {model: (ROOT / f"{model}-Progress.cfg").read_text(encoding="utf-8") for model in rules}
        variants = {(model, rule): originals[model].replace(rule, "") for model in rules for rule in rules[model].split()}
        for (model, rule), profile in parse_profiles(variants).items():
            with self.subTest(model=model, rule=rule), self.assertRaisesRegex(ValueError, rule):
                verify_profile(f"{model}-Progress", profile)

    def test_a_control_or_a_comment_cannot_supply_a_missing_ordinary_rule(self):
        name = "ProbeStartup-Progress"
        original = (ROOT / f"{name}.cfg").read_text(encoding="utf-8")
        substitutes = ("", "(* NoLateCommand *)", "NoLateCommandExtra", "\nPROPERTY NoLateCommand\nINVARIANTS",
                       "\n\\* INVARIANT NoLateCommand\n")
        self.assert_profiles(name, [
            original.replace("NoLateConnect NoLateCommand", "NoLateCommand\n    NoLateConnect"),
        ], [original.replace("NoLateCommand", edit) for edit in substitutes], "NoLateCommand")

    def test_isolated_runs_include_nested_modules_or_report_which_one_is_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            for root in ("SendRetry", "RetryWorkerJoin", "RetryTurns", "RetryStopJoin"):
                with self.subTest(root=root):
                    target = path / root
                    target.mkdir()
                    check.stage_modules(ROOT, target, (root,))
                    self.assertTrue((target / "WorkerHandoff.tla").is_file())
            with self.assertRaisesRegex(FileNotFoundError, "WorkerHandoff"):
                check.stage_modules(path, path, ("SendRetry",))

    def test_rejection_witnesses_explain_which_action_was_declined(self):
        guard = check.EXPECTED["ExecutionDependencies-GuardReach"]
        startup = check.EXPECTED["SendRetry-RejectionReach"]
        self.assertIn("shutdown", check.EXPLAIN[guard])
        self.assertIn("factory", check.EXPLAIN[startup])

    def test_control_cannot_pass_twice_under_different_names(self):
        early = 'SPECIFICATION Run\nCONSTANT Fault = "report"\nINVARIANT RetryPlace'
        duplicate = 'SPECIFICATION Run CONSTANTS Fault(* old (* comment *) setting *)="report" INVARIANT RetryPlace'
        profiles = {"RetryWorkerJoin-Report": early, "RetryWorkerJoin-Lost": duplicate}
        with self.assertRaisesRegex(ValueError, "RetryWorkerJoin-Report.*RetryWorkerJoin-Lost"):
            check_distinct_controls(profiles)

    def test_equivalent_probes_cannot_replace_a_different_control_or_witness(self):
        examples = {"ProbeHandoff-EraseInterrupted": "ProbeHandoff-EraseRetired",
                    "ProbeStartup-Invent": "ProbeStartup-NoRestore",
                    "ProbeSetup-StatusReach": "ProbeSetup-PriorReach",
                    "ProbeCapture-InsideReach": "ProbeCapture-HeldReach"}
        originals = {name: (ROOT / f"{other}.cfg").read_text(encoding="utf-8") for name, other in examples.items()}
        for name, profile in parse_profiles(originals).items():
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, name):
                verify_profile(name, profile)

    def test_control_inputs_are_distinct_within_one_model_and_expected_violation(self):
        check_distinct_controls({name: (ROOT / (name + ".cfg")).read_text(encoding="utf-8")
                                 for model, suffixes in check.CHECKS.items() for suffix in suffixes
                                 for name in [model + "-" + suffix]})

    def test_redundant_settings_cannot_make_the_same_control_distinct(self):
        for original, duplicate, extra in (
                ("ProbeStartup-Command", "ProbeStartup-ReadEntry", "CONSTRAINT ConnectedCommand"),
                ("PooledDiagnostic-LostLease", "PooledDiagnostic-Drain", 'CONSTANT job = "observed"')):
            with self.subTest(duplicate=duplicate):
                profile = (ROOT / (original + ".cfg")).read_text(encoding="utf-8")
                with self.assertRaisesRegex(ValueError, duplicate):
                    check_distinct_controls({original: profile, duplicate: profile + "\n" + extra})

    def test_incomplete_or_empty_exploration_fails(self):
        message = "Model checking completed. No error has been found.\n"
        for counts in ("", "1 states generated, 1 distinct states found, 0 states left on queue.",
                       "30 states generated, 15 distinct states found, 3 states left on queue."):
            with self.subTest(counts=counts), self.assertRaises(ValueError):
                check_result("Admission-Safety", 0, message + counts)

    def test_use_the_final_summary_even_with_localized_progress_lines(self):
        output = ("Progress(1): 3.000 states generated, 1.600 distinct states found, 0 states left on queue.\n"
                  "Model checking completed. No error has been found.\n"
                  "3000 states generated, 1600 distinct states found, 0 states left on queue.")
        self.assertEqual("1600 states", check_result("Admission-Safety", 0, output))
        with self.assertRaises(ValueError):
            check_result("Admission-Jump", 0, output)
        with self.assertRaisesRegex(ValueError, "incomplete"):
            check_result("Admission-Safety", 0, output + "\n3001 states generated, 1601 distinct states found, 1 states left on queue.")

    def test_control_requires_the_expected_rule_and_an_actual_trace(self):
        violation = "Error: Invariant Fifo is violated.\n"
        trace = "State 1: <Initial predicate>\nState 2: <Allocate(\"direct\") line 10, col 2 of module Admission>"
        self.assertIn("overtook", check_result("Admission-Jump", 12, violation + trace))
        for code, output in [(12, violation), (12, violation.replace("Fifo", "Other") + trace),
                             (75, violation + trace), (12, "Error: Parser failure\n" + violation + trace)]:
            with self.subTest(code=code, output=output), self.assertRaises(ValueError):
                check_result("Admission-Jump", code, output)

    def test_repeat_is_distinct_from_a_new_turn(self):
        trace = ('State 1: <Initial predicate>\nState 2: <Offer line 25, col 12 of module Dispatch>\n'
                 'Back to state 2: <Decline("Billing") line 40, col 12 of module Dispatch>')
        self.assertEqual('Offer -> Decline("Billing") (repeat from 2)', action_trace(trace))


if __name__ == "__main__":
    unittest.main()
