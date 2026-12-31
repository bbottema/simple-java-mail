"""Trace identity is semantic. Only the trigger from a negative control survives."""
import copy
import unittest

from execution_trace import action, decode, parse_json, trigger


def trace(*actions):
    states = [[i, {"held": [], "queue": ["listener", "direct"]}] for i in range(1, len(actions) + 2)]
    edges = []
    for i, action in enumerate(actions):
        name, *actor = action.split()
        info = {"name": name, "location": {"module": "Admission"}}
        if actor:
            info.update(parameters=["c"], context={"c": actor[0]})
        edges.append([states[i], info, states[i + 1]])
    return {"vars": ["held", "queue"], "counterexample": {"state": states, "action": edges}}


class TraceReaderTest(unittest.TestCase):
    def test_participant_ids_require_the_integer_in_the_model(self):
        def check_only(participant):
            return action({"name": "CheckOnly", "location": {"module": "SharedClose"},
                           "parameters": ["i"], "context": {"i": participant}}, "SharedClose")

        self.assertEqual("CheckOnly 1", check_only(1))
        for value in (True, 1.0, 2.0):
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "invalid i"):
                check_only(value)

    def test_graph_order_and_identity(self):
        raw = trace("Join listener", "Allocate listener", "Close", "Drain")
        raw["counterexample"]["action"].reverse()
        raw["counterexample"]["state"].reverse()
        path = decode(raw)
        self.assertEqual(["Join listener", "Allocate listener", "Close", "Drain"], path.actions)
        self.assertEqual(["listener", "direct"], path.states[0]["queue"])
        self.assertEqual(["hold-grant", "retire"], trigger("Admission-Split", path))

    def test_faulty_winner_is_never_an_instruction(self):
        raw = trace("Join listener", "Join direct", "Allocate direct")
        self.assertEqual(["queue-listener", "queue-direct"], trigger("Admission-Jump", decode(raw)))

    def test_ambiguous_or_reversed_action_is_rejected(self):
        for action in ("Action", "Join", "Join nobody", "Enter", "Close listener", "Allocate listener"):
            with self.subTest(action=action), self.assertRaises(ValueError):
                trigger("Admission-Split", decode(trace(action, "Allocate listener", "Close", "Drain")))
        with self.assertRaises(ValueError):
            trigger("Admission-Split", decode(trace("Allocate listener", "Join listener", "Close", "Drain")))

    def test_bad_graph(self):
        for damage in ("missing", "extra", "dangling", "mismatch", "disconnected", "signature"):
            raw = trace("Join listener", "Allocate listener")
            edges = raw["counterexample"]["action"]
            if damage == "missing":
                edges.pop()
            if damage == "extra":
                edges.append(edges[0])
            if damage == "dangling":
                edges[-1][2] = [99, {}]
            if damage == "mismatch":
                edges[0][0] = [1, {"held": [], "queue": ["direct", "listener"]}]
            if damage == "disconnected":
                edges[-1][2] = edges[0][0]
            if damage == "signature":
                edges[-1][1]["context"]["other"] = "unexpected"
            with self.subTest(damage=damage), self.assertRaises(ValueError):
                decode(raw)

    def test_cycles_and_stuttering_are_not_repeated_inputs(self):
        for target in (1, 2):
            raw = trace("Close")
            edge = copy.deepcopy(raw["counterexample"]["action"][0])
            edge[0] = edge[2]
            edge[2] = raw["counterexample"]["state"][target - 1]
            raw["counterexample"]["action"].append(edge)
            path = decode(raw)
            self.assertEqual(["Close"], path.actions)
            self.assertEqual(target, path.loop["target"])
            self.assertEqual("stutter" if target == 2 else "cycle", path.loop["kind"])
            with self.assertRaises(ValueError):
                trigger("Admission-Split", path)

    def test_json_is_strict(self):
        for invalid in ('{"id":"a","id":"b"}', '{} {}', '{"id":NaN}'):
            with self.assertRaises(ValueError):
                parse_json(invalid)

    def test_sets_can_be_reordered_but_queue_order_stays_observable(self):
        raw = trace("Join direct")
        raw["counterexample"]["state"][0][1]["held"] = ["listener", "direct"]
        raw["counterexample"]["action"][0][0] = [1, {"held": ["direct", "listener"], "queue": ["listener", "direct"]}]
        path = decode(raw)
        self.assertEqual(["direct", "listener"], path.states[0]["held"])
        self.assertEqual(["listener", "direct"], path.states[0]["queue"])

    def test_inconsistent_actor_names_and_parameter_types_fail(self):
        for error in ("actor", "module", "wrong-parameter", "non-string"):
            raw = trace("Join listener")
            info = raw["counterexample"]["action"][0][1]
            if error == "actor":
                info["context"]["c"] = "alien"
            if error == "module":
                info["location"]["module"] = "AnotherModel"
            if error == "wrong-parameter":
                info.update(parameters=["other"], context={"other": "listener"})
            if error == "non-string":
                info["context"]["c"] = ["listener"]
            with self.subTest(error=error), self.assertRaises(ValueError):
                decode(raw, "Admission")

    def test_equal_but_differently_typed_edges_are_inconsistent(self):
        raw = trace("Close")
        raw["vars"].append("draining")
        for _, values in raw["counterexample"]["state"]:
            values["draining"] = False
        edges = raw["counterexample"]["action"]
        edges[0][0] = copy.deepcopy(edges[0][0])
        edges[0][0][1]["draining"] = 0
        with self.assertRaises(ValueError):
            decode(raw)
