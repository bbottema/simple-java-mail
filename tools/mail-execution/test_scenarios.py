"""The accepted TLA+ actions alone determine the set of permitted histories."""
import tempfile
import unittest
from pathlib import Path

import check
from scenarios import cases, compare, propose
from scenario_model import histories


class ScenarioTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jar = check.checker(None)
        cls.work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.work.cleanup)
        cls.directory = Path(cls.work.name)

    def test_return_and_close_reconverge_without_losing_the_first_observation(self):
        actual = histories(self.jar, cases()["listener-return-race"], self.directory)
        self.assertEqual([["open/held", "closing/held", "retired/free"],
                          ["open/held", "open/free", "retired/free"]], actual)

    def test_gate_decides_whether_shutdown_or_rejection_won(self):
        actual = histories(self.jar, cases()["alarm-race"], self.directory)
        self.assertEqual([["held", "released", "scheduler-rejected", "draining/free"],
                          ["held", "revoked", "mailer-closed", "draining/free"]], actual)

    def test_blocked_schedule_fails_even_if_another_path_finishes(self):
        case = cases()["listener-return-race"]
        with self.assertRaisesRegex(ValueError, "Deadlock|blocked"):
            histories(self.jar, case, self.directory, steps=[("Join(\"listener\")", None),
                       ("Allocate(\"listener\")", None), ("Enter", None), ("(Close \\/ Exit)", "Listener"),
                       ("Close", "Listener"), ("Drain", "Listener")])

    def test_no_missing_or_extra_histories_even_when_a_valid_witness_remains(self):
        expected = propose(cases()["alarm-race"], [["held", "released", "scheduler-rejected", "draining/free"],
                                                   ["held", "revoked", "mailer-closed", "draining/free"]])
        compare(expected, dict(expected, histories=expected["histories"][::-1]))
        for bad in ([], expected["histories"][1:], expected["histories"] + [["invented"]], expected["histories"] * 2):
            with self.assertRaises(ValueError):
                compare(expected, dict(expected, histories=bad))
        with self.assertRaises(ValueError):
            compare(expected, dict(expected, inputs=expected["inputs"][::-1]))

    def test_reference_coverage_includes_independent_orderings(self):
        manifest = cases()
        self.assertIn("listener-transfer", manifest)
        self.assertIn("listener-return-race", manifest)
        self.assertIn("alarm-installed-first", manifest)
        self.assertIn("alarm-race", manifest)
        self.assertIn("alarm-open", manifest)
        self.assertIn("listener-granted-close", manifest)
        self.assertIn("listener-abandoned", manifest)
        self.assertIn("fifo-withdraw", manifest)
        self.assertIn("fifo-live", manifest)
        self.assertIn("alarm-revoked", manifest)
        self.assertIn("alarm-closed", manifest)
        self.assertIn("alarm-waiting", manifest)
        self.assertIn("alarm-installed-late", manifest)
        self.assertIn("alarm-expired", manifest)
        for case in manifest.values():
            self.assertTrue(case.checkpoints, case.id)
            self.assertEqual(len(case.checkpoints), sum(bool(p) for _, p in case.steps), case.id)

    def test_fixture_ownership_is_fixed_by_the_reviewed_driver(self):
        from scenarios import catalogs, OWNERS
        inventory = cases()
        by_module = catalogs(inventory)
        self.assertIn("listener-transfer", by_module["simple-java-mail"])
        self.assertIn("daemon-admission-shared", by_module["cli-module"])
        self.assertTrue(set(by_module["simple-java-mail"]).isdisjoint(by_module["cli-module"]))
        self.assertEqual(set(OWNERS), {case.profile.driver for case in inventory.values()})
        with self.assertRaisesRegex(ValueError, "missing drivers"):
            catalogs({k: v for k, v in inventory.items() if v.profile.driver != "daemon-registry"})
        case = inventory["daemon-admission-shared"]
        from dataclasses import replace
        for profile in (replace(case.profile, driver="unregistered"),
                        replace(case.profile, suite="WorkerReplayTest"),
                        replace(case.profile, spec=inventory["listener-transfer"].profile.spec)):
            with self.assertRaises(ValueError):
                catalogs({case.id: replace(case, profile=profile)})

    def test_manifest_has_an_independent_inventory(self):
        from scenarios import validate_inventory
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in ("manifest", "example"):
                (directory / (name + ".json")).write_text("{}", encoding="utf-8")
            for ids in ([], ["example", "example"], ["missing"], ["example", "extra"]):
                with self.assertRaises(ValueError):
                    validate_inventory(directory, ids, {"example"})
            validate_inventory(directory, ["example"], {"example"})
            (directory / "orphan.json").touch()
            with self.assertRaises(ValueError):
                validate_inventory(directory, ["example"], {"example"})

    def test_java_and_python_reject_the_same_bad_fixtures(self):
        from execution_trace import parse_json
        from scenarios import FIXTURES
        template = (FIXTURES / "listener-transfer.json").read_text(encoding="utf-8")
        fields = (FIXTURES / "invalid-fields.txt").read_text(encoding="utf-8").splitlines()
        self.assertTrue(fields)
        for field in fields:
            with self.subTest(field=field), self.assertRaises(ValueError):
                compare(parse_json(template), parse_json(template.replace("{", "{ " + field + ",", 1)))

    def test_real_model_rejects_stale_fixture_and_missing_alternative(self):
        from execution_trace import parse_json
        from scenarios import FIXTURES
        case = cases()["alarm-race"]
        fixture = parse_json((FIXTURES / "alarm-race.json").read_text(encoding="utf-8"))
        expected = propose(case, histories(self.jar, case, self.directory))
        compare(expected, fixture)
        with self.assertRaisesRegex(ValueError, "alarm-race histories"):
            compare(expected, dict(fixture, histories=fixture["histories"][:1]))
        with self.assertRaisesRegex(ValueError, "alarm-race inputs"):
            compare(expected, dict(fixture, inputs=["request", "shutdown", "reject"]))
