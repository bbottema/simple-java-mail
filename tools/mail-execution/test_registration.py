"""Cross-model checks use the same catalogue that supplies the reviewed fixtures."""
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

import check
from execution_trace import Trace, action, decode, trigger
from scenario_model import histories
from scenarios import cases, compare, from_trace, propose


class RegistrationTest(unittest.TestCase):
    def test_worker_configurations_change_observable_room(self):
        registry = cases()
        jar = check.checker(None)
        with tempfile.TemporaryDirectory() as tmp:
            for name, result in (("worker-inline", ["pending/busy", "complete/busy", "complete/free"]),
                                 ("worker-buffered", ["pending/free", "complete/free", "complete/free"]),
                                 ("worker-deferred", ["pending/busy", "complete/busy", "complete/free", "complete/free"])):
                with self.subTest(name=name):
                    case = registry[name]
                    self.assertEqual("SendRetry", case.model)
                    self.assertEqual([result], histories(jar, case, Path(tmp)))

    def test_contract_cannot_change_inputs_or_actors_silently(self):
        case = cases()["worker-inline"]
        expected = propose(case, [["pending/busy", "complete/busy", "complete/free"]])
        self.assertEqual("inline", expected["variant"])
        self.assertEqual({"workers": 1, "queue": 0}, expected["bounds"])
        self.assertEqual(["sender", "competitor"], expected["actors"])
        for patch in (dict(actors=["sender"]), dict(driver="timer"), dict(variant="bogus"),
                      dict(bounds={"workers": True, "queue": 0}), dict(bounds={"workers": 1, "queue": 1}),
                      dict(inputs=["exit", "submit"]), dict(model="Admission")):
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                compare(expected, dict(expected, **patch))
        with self.assertRaises(ValueError):
            propose(replace(case, inputs="not-an-action"), [])

    def test_fault_controls_must_never_drive_the_accepted_model(self):
        case = cases()["worker-inline"]
        self.assertEqual("SendRetry-EarlyRelease", case.source)
        self.assertFalse(case.profile.constants["ReleaseBeforeReporting"])
        self.assertFalse(case.profile.constants["StopOverridesAcceptance"])
        self.assertEqual("All", case.profile.constants["Guard"])

    def test_cycle_recovers_an_opportunity_not_the_chosen_listener(self):
        raw = rotation()
        path = decode(raw, "Dispatch")
        self.assertEqual("Offer", path.loop["action"])
        self.assertEqual(2, path.loop["target"])
        self.assertEqual(["offer", "decline-offered", "offer"], trigger("Dispatch-Fixed", path))
        for index in (0, 2):
            changed = rotation()
            changed["counterexample"]["action"][index][1]["name"] = "Unsupported"
            with self.assertRaises(ValueError):
                decode(changed, "Dispatch")
        # A jump back into a different part of a cycle must not pass as the same witness.
        raw["counterexample"]["action"][-1][2] = raw["counterexample"]["state"][0]
        with self.assertRaises(ValueError):
            trigger("Dispatch-Fixed", decode(raw, "Dispatch"))

    def test_equivalent_witnesses_preserve_the_same_trigger(self):
        accepted = cases()["worker-inline"]
        for permit in ("True", "False"):
            actions = ["Publish True", "EnterProvider", "ReplyWith Accepted", "ReleaseWith True " + permit]
            self.assertEqual(accepted.inputs, from_trace(accepted, Trace([], actions, None)).inputs)
        for action in ("ReleaseWith False False", "StopOrDeadline"):
            with self.assertRaises(ValueError):
                from_trace(accepted, Trace([], actions[:3] + [action], None))

        # A caller that left the queue before the grant did not affect Billing.
        granted = cases()["listener-granted-close"]
        steps = ["Join direct", "Join listener", "Withdraw direct", "Allocate listener", "Close", "Drain"]
        self.assertEqual(granted.inputs, from_trace(granted, Trace([], steps, None)).inputs)
        with self.assertRaises(ValueError):
            from_trace(granted, Trace([], steps[:2] + steps[3:], None))

    def test_changed_arrivals_do_not_replace_a_historical_schedule(self):
        changed = Trace([], ["Join direct", "Join listener", "Allocate listener"], None)
        with self.assertRaisesRegex(ValueError, "triggering inputs changed"):
            from_trace(cases()["fifo-live"], changed)

    def test_repeated_offer_can_also_close_at_the_decline(self):
        raw = rotation()
        states, edges = (raw["counterexample"][field] for field in ("state", "action"))
        # Same cycle, with an extra transition in the finite prefix.
        states.append([4, {"last": "Billing"}])
        edges[2][-1] = states[3]
        edges.append([states[3], edges[1][1], states[2]])
        self.assertEqual(["offer", "decline-offered", "offer"], trigger("Dispatch-Fixed", decode(raw, "Dispatch")))

    def test_real_rotation_control_supplies_a_finite_trigger(self):
        with tempfile.TemporaryDirectory() as tmp:
            trace = check.check(check.checker(None), "Dispatch", "Fixed", Path(tmp))
        self.assertEqual(["offer", "decline-offered", "offer"], trigger("Dispatch-Fixed", trace))

    def test_argument_order_is_named_but_types_are_exact(self):
        event = dict(name="ReleaseWith", location=dict(module="SendRetry"), parameters=["permit", "cleanupOK"],
                     context=dict(permit=False, cleanupOK=True))
        self.assertEqual("ReleaseWith True False", action(event, "SendRetry"))
        for error in (0, 1, None, "TRUE"):
            event["context"]["permit"] = error
            with self.assertRaises(ValueError):
                action(event, "SendRetry")

    def test_nested_sets_in_worker_and_route_traces_are_order_independent(self):
        for module, verb, record, field, members in (
                ("Routing", "SelectMember", "pool", "members", ["C", "B", "A"]),
                ("SendRetry", "TakeReport", "send", "owners", ["C", "B", "A"]),
                ("SendRetry", "WorkerExit", "send", "entries", [3, 1, 2])):
            with self.subTest(field=field):
                start, end = [1, {record: {field: members}}], [2, {record: {field: []}}]
                event = dict(name=verb, location=dict(module=module))
                other_order = [1, {record: {field: members[::-1]}}]
                trace = {"vars": [record], "counterexample": {"state": [start, end], "action": [[other_order, event, end]]}}
                self.assertEqual(sorted(members), decode(trace, module).states[0][record][field])
                other_order[1][record][field] = members + members
                with self.assertRaises(ValueError):
                    decode(trace, module)

    def test_missing_actor_and_wrong_parameter_type_are_rejected(self):
        for changes in ({"context": {}, "parameters": []}, {"context": {"i": "Other"}},
                        {"context": {"i": 1}}, {"parameters": ["id"]}):
            raw = rotation()
            raw["counterexample"]["action"][1][1].update(changes)
            with self.subTest(changes=changes), self.assertRaises(ValueError):
                decode(raw, "Dispatch")


def rotation():
    def event(name, **context):
        return dict(name=name, location=dict(module="Dispatch"), context=context, parameters=list(context))

    first = [1, {"last": "none"}]
    queued = [2, {"last": "Billing"}]
    idle = [3, {"last": "Billing"}]
    return {"vars": ["last"], "counterexample": {"state": [first, queued, idle], "action": [
        [first, event("Offer"), queued],
        [queued, event("Decline", i="Billing"), idle],
        [idle, event("Offer"), queued],
    ]}}
