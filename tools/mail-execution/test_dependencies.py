"""Exercise individual waits, including cases where earlier work has already succeeded."""
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
import xml.etree.ElementTree as ET

import check
import handoff_checks
import wait_contracts
from boundary_evidence import qualified_class, required_cases
from execution_trace import Trace
from scenarios import cases, from_trace
from scenario_model import histories


class DependencyTest(unittest.TestCase):
    def test_failed_credentials_allow_another_route_without_opening_the_first_socket(self):
        case = cases()["probe-token-failure"]
        failure = replace(case, id="ordinary-token-failure", inputs="pickup token fail decide routes")
        self.assertEqual([["requested", "requested", "reported"]], histories(self.jar, failure, self.reports))

    def test_setup_socket_is_independent_of_the_next_login(self):
        # A stopped setup has already connected once. The later route must remain untouched.
        setup = cases()["probe-setup-interrupted"]
        socket = replace(setup, id="after-connection", inputs=setup.inputs + " socket")
        observed = histories(self.jar, socket, self.reports)
        self.assertEqual([["skipped", "skipped", "interrupted", "requested", "started", "interrupted"]], observed)

    def test_diagnostic_controls_challenge_distinct_obligations(self):
        for model, controls in {
            "ProbeStartup": {"Premature": "Reject", "Discarded": "Pickup", "Restart": "Reject", "Abandon": "SetupWrite",
                             "Revive": "Pickup", "EarlyReport": "Reject", "InvalidContact": "Discover",
                             "LocalToken": "RequestToken", "BypassCleanup": "SetupReply", "NoRestore": "Exit",
                             "LoseClaim": "Reject", "SkipReady": "Connect", "Invent": "Exit", "EarlyPeer": "TokenFailure",
                             "InvalidWrite": "Discover", "ReadEntry": "SetupWrite", "Command": "SetupWrite",
                             "SkipToken": "TokenReady"},
            "PooledDiagnostic": {"LostLease": "Request", "Drain": "Request"},
            "ProbeHandoff": {"RetiredPeer": "CheckPeer", "MissingPeer": "Finish", "Partial": "Publish",
                             "EarlyResult": "Return", "FalseStop": "Publish", "NoRestore": "Publish",
                             "EraseRetired": "Publish", "EraseInterrupted": "Publish", "Invent": "Publish", "SkipClose": "Reset"},
            "ProbeCapture": {"Wait": "Reenter", "InnerExit": "Reenter", "Sticky": "CheckAgain", "InsideGap": "EnterInner"},
        }.items():
            for control, last in controls.items():
                with self.subTest(model=model, control=control):
                    self.assertIn(control, check.CHECKS[model])
                    trace = check.check(self.jar, model, control, self.reports)
                    self.assertEqual(last, trace.actions[-1])
                    before, after = trace.states[-2:]
                    if control in {"ReadEntry", "Command"}:
                        self.assertEqual("setup", before["interruptedAt"])
                        self.assertFalse(before["flag"])
                        self.assertIs(control == "Command", before["remembered"])
                        self.assertEqual("issued", after["command"])
                    if control in {"EraseRetired", "EraseInterrupted"}:
                        cause = ("afterPeer", "none") if control == "EraseRetired" else ("none", "afterPeer")
                        self.assertEqual(cause, (before["retiredAt"], before["interruptedAt"]))
                        self.assertEqual(("contacted", "skipped"), (before["peer"], after["peer"]))
                    if control in {"Invent", "NoRestore"}:
                        self.assertIs(control == "Invent", before["interruptedAt"] == "none")
                        self.assertIs(control == "NoRestore", before["remembered"])
                        self.assertFalse(before["flag"])
                        self.assertIs(control == "Invent", after["flag"])
                    if model == "PooledDiagnostic":
                        expected = (["first"], "draining") if control == "Drain" else ([], "open")
                        self.assertEqual(expected, (after["leases"], after["shutdown"]))

    def test_supply_and_disposal_are_required_at_the_earlier_interleaving(self):
        returned = check.check(self.jar, "ProbeStartup", "SupplyReach", self.reports)
        self.assertTrue(returned.states[-2]["rejected"])
        self.assertTrue(returned.states[-1]["supplied"])
        retired = check.check(self.jar, "ProbeHandoff", "BeforeResetReach", self.reports)
        self.assertLess(retired.actions.index("CloseMember"), retired.actions.index("Reset"))
        self.assertTrue(retired.states[retired.actions.index("Return")]["disposed"])
        case = replace(cases()["probe-visit-peer"], id="member-before-reply",
                       inputs="release admit member reply reset close return peer finish report")
        self.assertEqual([["contacted", "accepted", "confirmed", "success", "success"]],
                         histories(self.jar, case, self.reports))

    def test_picked_up_worker_can_request_credentials_on_either_side_of_rejection(self):
        setup = cases()["probe-setup-continue"]
        for order in ("reject token", "token reject"):
            with self.subTest(order=order):
                case = replace(setup, id="pickup-" + order.replace(" ", "-"),
                               inputs=f"pickup {order} ready connect reply write cleanup peer")
                self.assertEqual([["issued", "requested", "reported"]], histories(self.jar, case, self.reports))

    def test_competing_diagnostic_can_acquire_before_settings_capture(self):
        # The saved scenario already drives capture before acquisition. Both reach the same held state.
        case = replace(cases()["probe-nested-capture"], id="diagnostic-first",
                       inputs="acquire capture nested return verify")
        self.assertEqual([["refused", "done"]], histories(self.jar, case, self.reports))

    def test_setup_controls_distinguish_the_actual_effect(self):
        self.assertIsNone(check.check(self.jar, "ProbeSetup", "Progress", self.reports))
        for control, facts in {
            "Continue": {"requested": True, "observed": True},
            "Block": {"requested": False, "signal": "none"},
            "Nested": {"response": "malformed", "observed": False, "flag": False},
            "Drop": {"response": "positive", "observed": False},
            "Blame": {"withheld": True, "response": "positive", "result": "failure"},
            "Erase": {"response": "refused", "result": "stopped"},
            "Visit": {"observed": True, "peer": "visited"},
            "HealthyReach": {"requested": True, "peer": "visited", "result": "success"},
            "NestedReach": {"observed": True, "response": "malformed", "peer": "skipped"},
            "RefusalReach": {"response": "refused", "requested": False, "result": "failure", "peer": "visited"},
            "LateStopReach": {"requested": True, "signal": "cleanup", "result": "stopped", "peer": "skipped"},
            "ReplacementReach": {"replaced": True, "signal": "pending", "observed": False, "requested": False},
        }.items():
            with self.subTest(control=control):
                trace = check.check(self.jar, "ProbeSetup", control, self.reports)
                last = trace.states[-1]
                self.assertEqual(facts, {key: last[key] for key in facts})
                if control in {"Nested", "NestedReach"}:
                    entry = trace.actions.index("Reenter")
                    self.assertTrue(trace.states[entry]["flag"])
                    self.assertEqual("pending", trace.states[entry]["signal"])
                    self.assertIs(control == "NestedReach", trace.states[entry + 1]["observed"])
                    if control == "Nested":
                        self.assertEqual("Reenter", trace.actions[-1])
                if control == "ReplacementReach":
                    self.assertLess(trace.actions.index("Interrupt"), trace.actions.index("Replace"))

    def test_disposal_distinguishes_the_attempt_from_the_observed_outcome(self):
        for control, status, target, outcome, released, result, secondary in (
                ("Leak", "threw", "none", "notCalled", False, "pending", False),
                ("Raw", "open", "raw", "failed", False, "pending", False),
                ("Repeat", "closed", "wrapper", "released", True, "pending", False),
                ("FalseRelease", "open", "wrapper", "failed", True, "pending", False),
                ("Pretend", "open", "wrapper", "failed", False, "success", False),
                ("EraseCleanup", "open", "wrapper", "failed", False, "failure", False),
                ("FailureReach", "open", "wrapper", "failed", False, "cleanup", False),
                ("StatusReach", "threw", "wrapper", "released", True, "cleanup", False),
                ("PriorReach", "closed", "none", "notCalled", True, "success", False),
                ("SecondaryReach", "open", "wrapper", "failed", False, "failure", True)):
            with self.subTest(control=control):
                trace = check.check(self.jar, "ProbeSetup", control, self.reports)
                self.assertEqual("Dispose" if result == "pending" else "Decide", trace.actions[-1])
                state = trace.states[-1]
                self.assertEqual("wrapper", state["owner"])
                self.assertEqual({"seen": status, "by": target, "outcome": outcome, "released": released},
                                 state["disposal"])
                self.assertEqual((result, secondary), (state["result"], state["secondary"]))
                if control == "Leak":
                    self.assertEqual("throw", state["response"])
                if control in {"EraseCleanup", "SecondaryReach"}:
                    self.assertEqual("refused", state["reply"])

    def test_diagnostic_witnesses_reach_the_intended_work(self):
        healthy = check.check(self.jar, "ProbeStartup", "LocalTokenReach", self.reports)
        self.assertIn("Callback metadata support", healthy.actions)
        self.assertEqual("requested", healthy.states[-1]["credentials"])
        self.assertEqual("none", healthy.states[-1]["interruptedAt"])
        stopped = check.check(self.jar, "ProbeStartup", "LocalToken", self.reports)
        self.assertTrue(stopped.states[-1]["remembered"])
        self.assertFalse(stopped.states[-1]["flag"])
        member = check.check(self.jar, "ProbeHandoff", "EarlyMemberReach", self.reports)
        self.assertLess(member.actions.index("CloseMember"), member.actions.index("Enter"))
        self.assertEqual(("retired", "contacted", "retired"),
                         tuple(member.states[-1][k] for k in ("destination", "peer", "result")))
        nested = check.check(self.jar, "ProbeCapture", "NestedReach", self.reports)
        self.assertLess(nested.actions.index("LeaveInner"), nested.actions.index("Reenter"))
        self.assertEqual(("refused", "allowed"), tuple(nested.states[-1][k] for k in ("nested", "later")))
        inside = check.check(self.jar, "ProbeCapture", "InsideReach", self.reports)
        self.assertEqual(("active", "refused"), tuple(inside.states[-1][k] for k in ("inner", "nested")))
        held = check.check(self.jar, "ProbeCapture", "HeldReach", self.reports)
        self.assertEqual(("active", "held", "absent"), tuple(held.states[-2][k] for k in ("inner", "check", "nested")))
        self.assertEqual("refused", held.states[-1]["nested"])
        picked_up = check.check(self.jar, "ProbeStartup", "LatePickupReach", self.reports)
        self.assertLess(picked_up.actions.index("Pickup"), picked_up.actions.index("Reject"))
        self.assertEqual("Connect", picked_up.actions[-1])
        consumed = check.check(self.jar, "ProbeStartup", "ConsumedReach", self.reports)
        self.assertFalse(consumed.states[-2]["flag"])
        self.assertTrue(consumed.states[-2]["remembered"])
        self.assertEqual("cleanup", consumed.states[-1]["phase"])

    def test_completed_peer_survives_late_shutdown_and_interruption(self):
        case = cases()["probe-visit-peer"]
        # Sample at contact and again after publication. Changing the aggregate cannot erase the visit.
        names, steps = case.profile.actions["report"]
        report = (names + " finalPeer", steps + [("UNCHANGED vars", "peer")])
        profile = replace(case.profile, actions={**case.profile.actions, "report": report})
        for suffix, events, result in (("LateClosureReach", "retire", "success"),
                                       ("LateStopReach", "interrupt", "interrupted"),
                                       ("LateBothReach", "retire interrupt", "interrupted")):
            with self.subTest(events=events):
                trace = check.check(self.jar, "ProbeHandoff", suffix, self.reports)
                before, after = trace.states[-2:]
                self.assertEqual("Publish", trace.actions[-1])
                self.assertEqual("afterPeer" if "retire" in events else "none", before["retiredAt"])
                self.assertEqual("afterPeer" if "interrupt" in events else "none", before["interruptedAt"])
                self.assertEqual(("contacted", "contacted"), (before["peer"], after["peer"]))
                self.assertEqual(("success", result), (after["destination"], after["result"]))
                inputs = case.inputs.replace("peer finish", f"peer {events} finish")
                late = replace(case, id=suffix, profile=profile, inputs=inputs)
                self.assertEqual([["contacted", "accepted", "confirmed", "success", result, "contacted"]],
                                 histories(self.jar, late, self.reports))

    def test_pooled_diagnostics_reproduce_each_wait_before_replaying_the_guard(self):
        schedules = {case.id: case for case in cases().values() if case.model == "PooledDiagnostic"}
        blocked_on = {"diagnostic-own-lease": "absent", "diagnostic-busy-turn": "pool",
                      "diagnostic-last-place": "pool", "diagnostic-spare-place": "allocator"}
        self.assertEqual(blocked_on.keys(), schedules.keys())
        for profile in ("Progress", "Competing", "Reserved", "Allocator"):
            self.assertIsNone(check.check(self.jar, "PooledDiagnostic", profile, self.reports))
        for name, case in schedules.items():
            with self.subTest(name=name):
                overlap = blocked_on[name] != "absent"
                trace = check.check(self.jar, *case.source.split("-"), self.reports)
                self.assertEqual("stutter", trace.loop["kind"])
                self.assertEqual("monitor" if overlap else "pool", trace.states[-1]["nested"])
                self.assertEqual(blocked_on[name], trace.states[-1]["health"])
                before_pickup = name.endswith("-place")
                self.assertEqual(before_pickup, trace.states[-1]["setup"] == "callback")
                self.assertEqual(not before_pickup, bool(trace.states[-1]["leases"]))
                self.assertEqual([["refused", "finished" if overlap else "absent", "allowed"]],
                                 histories(self.jar, from_trace(case, trace), self.reports))
                with self.assertRaises(ValueError):
                    from_trace(case, Trace(trace.states, trace.actions[1:], trace.loop))

    def test_pooled_diagnostics_check_the_actual_lease_in_both_directions(self):
        for profile in ("Overlap", "Spare", "Dedicated", "Released", "Independent"):
            with self.subTest(profile=profile):
                trace = check.check(self.jar, "PooledDiagnostic", profile, self.reports)
                self.assertIn("Request", trace.actions)

    def test_probe_startup_controls_and_java_observations(self):
        expected = {
            "probe-session": ["skipped", "skipped", "interrupted"],
            "probe-inline": ["started", "reported"],
            "probe-rejected": ["skipped", "rejected"],
            "probe-before-token": ["skipped", "skipped", "interrupted"],
            "probe-token-source": ["skipped", "skipped", "interrupted"],
            "probe-token-failure": ["requested", "skipped", "interrupted"],
            "probe-before-connect": ["requested", "skipped", "interrupted"],
            "probe-invalid-interrupted": ["skipped", "interrupted"],
            "probe-invalid-continue": ["requested", "reported"],
            "probe-capture": ["skipped", "skipped", "interrupted"],
            "probe-address": ["skipped", "skipped", "interrupted"],
            "probe-prepared": ["skipped", "skipped", "interrupted"],
            "probe-support": ["skipped", "skipped", "interrupted"],
            "probe-local-continue": ["started", "requested", "reported"],
            "probe-setup-interrupted": ["skipped", "skipped", "interrupted"],
            "probe-setup-continue": ["issued", "requested", "reported"],
        }
        startup = {case.id: case for case in cases().values() if case.model == "ProbeStartup"}
        self.assertEqual(expected.keys(), startup.keys())
        self.assertIsNone(check.check(self.jar, "ProbeStartup", "Progress", self.reports))
        for name, case in startup.items():
            with self.subTest(name=name):
                trace = check.check(self.jar, *case.source.split("-"), self.reports)
                self.assertEqual(case.guarantee, check.EXPECTED[case.source])
                if ("local" in case.inputs or "session" in case.inputs) and "interrupt" in case.inputs:
                    state = trace.states[-1]
                    self.assertFalse(state["flag"] or state["remembered"])
                    self.assertEqual("started", state["connection"])
                self.assertEqual([expected[name]], histories(self.jar, from_trace(case, trace), self.reports))

    def test_retry_worker_controls_identify_which_acknowledgement_was_lost(self):
        for control, action, worker, report, releases in (
                ("Early", "Detach", False, True, 1),
                ("Report", "Report", True, False, 1),
                ("Lost", "Detach", False, False, 0)):
            with self.subTest(control=control):
                trace = check.check(self.jar, "RetryWorkerJoin", control, self.reports)
                state = trace.states[-1]
                self.assertEqual(action, trace.actions[-1])
                self.assertEqual(worker, state["send"]["workerOwed"])
                self.assertEqual(report, state["send"]["reportOwed"])
                self.assertEqual(releases, state["releases"])
                self.assertEqual(releases == 0, "retry" in state["admitted"])

    def test_interruption_on_either_side_of_the_probe_handoff(self):
        waiting = check.check(self.jar, "ProbeHandoff", "Early", self.reports)
        self.assertEqual(["Interrupt", "Release", "Enter"], waiting.actions)
        self.assertEqual("waiting", waiting.states[-1]["interruptedAt"])
        admission = check.check(self.jar, "ProbeHandoff", "AdmissionInterrupt", self.reports)
        self.assertEqual(["Release", "Interrupt", "Enter"], admission.actions)
        self.assertEqual("admitting", admission.states[-1]["interruptedAt"])
        for control, phase in (("Late", "Receive"), ("Reset", "Reset"), ("Close", "Close"),
                               ("Return", "Return"), ("Finish", "Finish")):
            with self.subTest(control=control):
                trace = check.check(self.jar, "ProbeHandoff", control, self.reports)
                actions = ["Release", "Enter", "Receive", "Reset", "Close", "Return", "Finish", "Publish"]
                actions.insert(actions.index(phase), "Interrupt")
                self.assertEqual(actions, trace.actions)
                self.assertEqual("success", trace.states[-1]["destination"])
                self.assertEqual("success" if control == "Finish" else "interrupted", trace.states[-1]["result"])
        preserved = check.check(self.jar, "ProbeHandoff", "ReplyReach", self.reports)
        self.assertEqual(["Enter", "Interrupt", "Receive", "Reset", "Close", "Return", "Finish", "Publish"],
                         preserved.actions[-8:])
        self.assertEqual(("accepted", "interrupted"),
                         (preserved.states[-1]["reply"], preserved.states[-1]["result"]))
        lost = check.check(self.jar, "ProbeHandoff", "LostReply", self.reports)
        self.assertEqual(preserved.actions, lost.actions)
        self.assertEqual(("absent", "interrupted"), (lost.states[-1]["reply"], lost.states[-1]["result"]))
        self.assertIsNone(check.check(self.jar, "ProbeHandoff", "Progress", self.reports))

    def test_a_correct_interruption_report_cannot_hide_a_later_connection(self):
        broken = check.check(self.jar, "ProbeHandoff", "Peer", self.reports)
        self.assertEqual(["Release", "Enter", "Interrupt", "Receive", "Reset", "Consume", "Return", "CheckPeer"],
                         broken.actions)
        state = broken.states[-1]
        self.assertFalse(state["flag"])
        self.assertTrue(state["remembered"])
        self.assertEqual(("interrupted", "contacted"), (state["destination"], state["peer"]))
        healthy = check.check(self.jar, "ProbeHandoff", "PeerReach", self.reports)
        self.assertEqual(["Close", "Return", "CheckPeer"], healthy.actions[-3:])
        self.assertEqual(("success", "contacted"), (healthy.states[-1]["destination"], healthy.states[-1]["peer"]))
        forgotten = check.check(self.jar, "ProbeHandoff", "Forget", self.reports)
        self.assertIn("Consume", forgotten.actions)
        self.assertFalse(forgotten.states[-1]["remembered"])
        self.assertEqual("success", forgotten.states[-1]["result"])

    def test_diagnostics_cannot_start_on_a_retired_path_or_lose_the_initiator(self):
        retired = check.check(self.jar, "ProbeHandoff", "Retired", self.reports)
        self.assertEqual(["Retire", "Release", "Enter"], retired.actions)
        self.assertEqual("receiving", retired.states[-1]["phase"])
        admission = check.check(self.jar, "ProbeHandoff", "AdmissionRetired", self.reports)
        self.assertEqual(["Release", "Retire", "Enter"], admission.actions)
        self.assertEqual("admitting", admission.states[-1]["retiredAt"])
        drained = check.check(self.jar, "ProbeHandoff", "Drain", self.reports)
        self.assertEqual(["RequestClose", "Drain"], drained.actions)
        self.assertEqual("waiting", drained.states[-1]["phase"])
        admitted = check.check(self.jar, "ProbeHandoff", "AdmittedReach", self.reports)
        self.assertEqual(["Release", "Enter", "Retire", "Receive", "Reset", "Close", "Return", "Finish", "Publish"],
                         admitted.actions)
        self.assertEqual(("success", "success"), (admitted.states[-1]["destination"], admitted.states[-1]["result"]))
        draining = check.check(self.jar, "ProbeHandoff", "DrainReach", self.reports)
        self.assertEqual(["Finish", "Drain"], draining.actions[-2:])
        self.assertEqual(("closed", "pending"), (draining.states[-1]["shutdown"], draining.states[-1]["result"]))

    def test_probe_replays_keep_the_reply_and_distinguish_cleanup_from_success(self):
        schedules = {case.id: case for case in cases().values() if case.model == "ProbeHandoff"}
        expected = {
            "probe-close-initiator": ["pending", "skipped", "accepted", "confirmed", "success", "retired", "closed"],
            "probe-close-stage": ["skipped", "accepted", "confirmed", "success", "retired"],
            "probe-close-member": ["contacted", "accepted", "confirmed", "success", "success"],
            "probe-wait": ["absent", "skipped", "interrupted", "interrupted"],
            "probe-retired": ["absent", "skipped", "retired", "retired"],
            "probe-admission-interrupt": ["absent", "skipped", "interrupted", "interrupted"],
            "probe-admission-retired": ["absent", "skipped", "retired", "retired"],
            "probe-drain": ["pending", "absent", "skipped", "retired", "retired", "closed"],
            "probe-normal": ["accepted", "confirmed", "success", "success"],
            "probe-admitted-retirement": ["accepted", "confirmed", "success", "success"],
            "probe-finish": ["accepted", "confirmed", "success", "interrupted"],
            "probe-stop-peer": ["skipped", "accepted", "confirmed", "interrupted", "interrupted"],
            "probe-visit-peer": ["contacted", "accepted", "confirmed", "success", "success"],
            **{name: ["accepted", "confirmed", "interrupted", "interrupted"]
               for name in ("probe-reply", "probe-reset", "probe-close", "probe-return")},
        }
        self.assertEqual(expected.keys(), schedules.keys())
        for name, case in schedules.items():
            with self.subTest(name=name):
                trace = check.check(self.jar, *case.source.split("-"), self.reports)
                if trace:
                    self.assertEqual(case.guarantee, check.EXPECTED[case.source])
                    case = from_trace(case, trace)
                self.assertEqual([expected[name]], histories(self.jar, case, self.reports))

    def test_capture_callback_cannot_block_the_other_reader(self):
        case = cases()["probe-nested-capture"]
        trace = check.check(self.jar, "ProbeCapture", "Wait", self.reports)
        self.assertEqual(["Capture", "Acquire", "Reenter"], trace.actions)
        self.assertEqual("held", trace.states[-1]["check"])
        self.assertEqual("waiting", trace.states[-1]["nested"])
        self.assertEqual([["refused", "done"]], histories(self.jar, from_trace(case, trace), self.reports))

        # A refusal before the independent reader takes the lock would miss the contention.
        overlap = check.check(self.jar, "ProbeCapture", "OverlapReach", self.reports)
        at_refusal = overlap.states[overlap.actions.index("Reenter") + 1]
        self.assertEqual("held", at_refusal["check"])
        self.assertEqual("refused", at_refusal["nested"])
        self.assertEqual("done", overlap.states[-1]["check"])

    def test_each_remaining_route_has_an_independent_obligation(self):
        for control, expected in (("RetiredPeer", "contacted"), ("MissingPeer", "absent"),
                                  ("WrongOwner", "skipped"), ("Partial", "skipped")):
            with self.subTest(control=control):
                last = check.check(self.jar, "ProbeHandoff", control, self.reports).states[-1]
                self.assertTrue(last["captured"])
                self.assertEqual(expected, last["peer"])
                if control == "WrongOwner":
                    self.assertNotEqual("none", last["memberClosedAt"])
                    self.assertEqual("none", last["retiredAt"])
                else:
                    self.assertNotEqual("none", last["retiredAt"])
                if control == "Partial":
                    self.assertEqual("success", last["result"])

    def test_stopped_setup_controls_reach_the_intended_boundary(self):
        for case, prefix in (("Lock", []), ("Match", ["Match"]), ("Observer", ["Reserve"])):
            with self.subTest(case=case):
                trace = check.check(self.jar, "ClaimSetup", case, self.reports)
                boundary = "Enter" if case == "Observer" else "Reserve"
                self.assertEqual([*prefix, "Stop", boundary], trace.actions)
                self.assertTrue(trace.states[-1]["decided"])

    def test_interrupt_and_lease_ownership_survive_notification(self):
        lost = check.check(self.jar, "ClaimSetup", "Cleared", self.reports)
        self.assertEqual(["Notify", "Pickup"], lost.actions[-2:])
        self.assertTrue(lost.states[-1]["cleared"])
        self.assertEqual("lease", lost.states[-1]["outcome"])
        busy = check.check(self.jar, "ClaimSetup", "Busy", self.reports)
        self.assertEqual("BorrowAgain", busy.actions[-1])
        self.assertTrue(busy.states[-2]["full"])
        settled = check.check(self.jar, "ClaimSetup", "ClearedReach", self.reports)
        self.assertEqual(["Dispose", "BorrowAgain"], settled.actions[-2:])
        self.assertEqual("interrupt", settled.states[-1]["outcome"])

    def test_pool_ticks_cover_validation_grant_and_pickup_even_with_an_overall_deadline(self):
        for case, phase in (("Validation", "validation"), ("Grant", "granted"), ("Pickup", "pickup")):
            with self.subTest(case=case):
                trace = check.check(self.jar, "PoolTime", case, self.reports)
                self.assertEqual(phase, trace.states[-2]["phase"])
        for case, phase, ticks in (("ImmediateReach", "done", 4), ("ZeroDeadlineReach", "returned", 5)):
            with self.subTest(case=case):
                trace = check.check(self.jar, "PoolTime", case, self.reports)
                state = trace.states[-1]
                self.assertTrue(state["immediate"])
                self.assertEqual((phase, ticks, 5 - ticks), (state["phase"], state["poolTicks"], state["total"]))

    def test_the_second_newsletter_still_needs_its_turn_after_the_invoice_finishes(self):
        for case in ("Second", "Freeze"):
            with self.subTest(case=case):
                trace = check.check(self.jar, "RetryPoolJoin", case, self.reports)
                last = trace.states[-1]
                self.assertIsNotNone(trace.loop)
                self.assertEqual(("closed", "gone", "done", "waiting"),
                                 (last["shutdown"], last["holder"], last["sender"], last["second"]))
                self.assertEqual("Noise", trace.loop["action"])
        self.assertIsNone(check.check(self.jar, "RetryPoolJoin", "Success", self.reports))

    def test_retry_cannot_hold_the_rate_turn_until_its_own_drain_finishes(self):
        trace = check.check(self.jar, "RetryPoolJoin", "Held", self.reports)
        last = trace.states[-1]
        self.assertEqual(("draining", "usingB", "needs", "miss", "sender"),
                         (last["shutdown"], last["phase"]["otherSend"], last["holder"], last["sender"], last["turn"]))
        self.assertIsNotNone(trace.loop)
        self.assertIsNone(check.check(self.jar, "RetryPoolJoin", "Progress", self.reports))

    def test_prior_order_is_decided_before_resumption_and_every_skipped_stage_counts(self):
        for name, result in [("retained-pool-refusal", ["C", "C/one"]),
                             ("retained-pool-after-a", ["C", "C/two"]),
                             ("retained-pool-before-b", ["C", "C/one"]),
                             ("retained-pool-switch-refused", ["C", "refused/BC"]),
                             ("retained-pool-switch-late", ["C", "accepted/CB"]),
                             ("rate-pool-delayed", ["peer", "peer", "waiting", "sender", "free"])]:
            case = cases()[name]
            with self.subTest(case=name):
                trace = check.check(self.jar, *case.source.split("-"), self.reports)
                self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                self.assertEqual([result], histories(self.jar, case, self.reports))
                with self.assertRaises(ValueError):
                    from_trace(case, Trace(trace.states, trace.actions[:-1], None))

    def test_retained_decisions_are_sampled_once_at_each_owner(self):
        for witness, owner, accepted in (("LatePrimaryReach", "A", True), ("TimelyMiddleReach", "B", False)):
            with self.subTest(witness=witness):
                trace = check.check(self.jar, "RetainedPoolJoin", witness, self.reports)
                state = trace.states[-1]
                self.assertLess(trace.actions.index("CheckA"), trace.actions.index("Observe"))
                self.assertLess(trace.actions.index("Observe"), trace.actions.index("CheckB"))
                self.assertEqual(("both", "none", owner), (state["strict"], state["atA"], state["atB"]))
                self.assertEqual((2, "accepted") if accepted else (1, "refused"), (state["reads"], state["result"]))
        late = check.check(self.jar, "RetainedPoolJoin", "AfterBothReach", self.reports)
        self.assertLess(late.actions.index("CheckB"), late.actions.index("Observe"))
        self.assertEqual(("none", "B", 2), tuple(late.states[-1][k] for k in ("atB", "incident", "reads")))

    def test_an_incident_cannot_be_moved_to_the_other_owner_or_across_a_check(self):
        case = cases()["retained-pool-after-a"]
        trace = check.check(self.jar, "RetainedPoolJoin", "Revisit", self.reports)
        changed = dict(trace.states[-1], incident="B", atB="B")
        with self.assertRaisesRegex(ValueError, "owner of refusal"):
            from_trace(case, Trace([*trace.states[:-1], changed], trace.actions, None))
        order = trace.actions.copy()
        observation = order.index("Observe")
        order[observation:observation + 2] = ["CheckB", "Observe"]
        with self.assertRaisesRegex(ValueError, "order of retained"):
            from_trace(case, Trace(trace.states, order, None))

    def test_reporting_after_grant_does_not_transfer_a_pool_tick_to_the_rate_wait(self):
        case = cases()["pool-time-after-grant"]
        self.assertEqual([["3", "1", "1", "1/2"]], histories(self.jar, case, self.reports))
        steps = case.steps.copy()
        grant = steps.index(("Grant", None))
        self.assertEqual(("Pool", None), steps[grant + 1])
        steps[grant:grant + 2] = [("Rate", None), ("Grant", None)]
        self.assertEqual([["3", "2", "2", "2/1"]], histories(self.jar, case, self.reports, steps=steps))

    def test_cleanup_launcher_cannot_wait_for_its_own_worker(self):
        wait = check.check(self.jar, "BatchCleanupLaunch", "SelfWait", self.reports)
        self.assertIn("CallClose", wait.actions)
        self.assertEqual("blocked", wait.states[-1]["launcher"])

    def test_permission_observations_distinguish_reserved_from_unreserved(self):
        registry = cases()
        for name, ownership in (("close", "available"), ("final", "reserved")):
            case = registry["core-demand-" + name]
            self.assertEqual([[ownership, "retained", "reusable"]], histories(self.jar, case, self.reports))

    def test_postconditions_identify_the_first_wrong_step(self):
        for model, fault, last in (
                ("RouteActivation", "RestoreEarly", "Restore"), ("RouteActivation", "InvalidBuild", "PrepareChild"),
                ("CoreDemand", "EraseClaim", "Reserve"), ("CoreDemand", "CompleteClaim", "Reserve"),
                ("CoreDemand", "ClosedEntry", "Recheck"), ("PinRoute", "ReplaceInput", "Observe unknown"),
                ("PinRoute", "Rewrite", "Dispose"), ("PinRoute", "ChangePolicy", "Build False True")):
            with self.subTest(model=model, fault=fault):
                trace = check.check(self.jar, model, fault, self.reports)
                self.assertEqual(last, trace.actions[-1])
                before, after = trace.states[-2:]
                if fault == "RestoreEarly":
                    self.assertEqual(("draining", "restoring", True), (before["pool"], after["phase"], after["held"]))
                elif fault == "InvalidBuild":
                    self.assertEqual(("invalid", "built"), (after["child"], after["phase"]))
                elif fault in ("EraseClaim", "CompleteClaim"):
                    self.assertEqual(["Check", "Claim", "Answer False", "Reserve"], trace.actions)
                    self.assertEqual(("pending", "refuse"), (before["owner"], before["permission"]))
                    self.assertEqual("empty" if fault == "EraseClaim" else "full", after["owner"])
                elif fault == "ClosedEntry":
                    self.assertEqual(["Check", "Answer True", "Reserve", "Close", "Recheck"], trace.actions)
                    self.assertTrue(before["closing"])
                    self.assertEqual("last", after["worker"])
                elif fault == "ChangePolicy":
                    self.assertFalse(after["allow"])
                else:
                    self.assertTrue(before["allow"])
                    self.assertEqual("none" if fault == "ReplaceInput" else "unknown", before["first"])
                    self.assertEqual(("outage", "outage"), (after["first"], after["reported"]))

    def test_legal_neighbors_reach_their_real_decisions(self):
        for model, run, action in (
                ("CoreDemand", "ClaimReturnReach", "Publish"), ("CoreDemand", "CloseReach", "Close"),
                ("RouteActivation", "PreparedReach", "Release"), ("RouteActivation", "DrainReach", "Release"),
                ("PinRoute", "UnknownReach", "Decide"), ("PinRoute", "StrictUnknownReach", "Decide")):
            with self.subTest(model=model, run=run):
                trace = check.check(self.jar, model, run, self.reports)
                self.assertEqual(action, trace.actions[-1])
                if model == "PinRoute":
                    self.assertEqual("stop", trace.states[-1]["visit"])
                    self.assertEqual("unknown", trace.states[-1]["first"])
                    self.assertEqual(run == "UnknownReach", trace.states[-1]["allow"])
                elif run == "ClaimReturnReach":
                    self.assertIn("Reserve", trace.actions)
                    self.assertEqual("pending", trace.states[-2]["owner"])
                elif run == "PreparedReach":
                    self.assertIn("CheckRegistration", trace.actions)
                    self.assertNotIn("RegisterChild", trace.actions)

    def test_refusals_control_the_actual_effects_in_each_preceding_state(self):
        for model, fault, last in (
                ("CoreDemand", "NoCheck", "Check"), ("CoreDemand", "NoRecheck", "Recheck"),
                ("CoreDemand", "FirstRefusal", "Reserve"), ("CoreDemand", "PublishAnyway", "Commit"),
                ("CoreDemand", "Skip", "Commit"), ("CoreDemand", "SkipReserve", "Reserve"),
                ("PinRoute", "NoAnswer", "Decide"), ("PinRoute", "Unknown", "Decide"),
                ("RouteActivation", "Early", "RegisterChild"), ("RouteActivation", "Release", "Release"),
                ("RouteActivation", "Reuse", "ClaimAgain"), ("RouteActivation", "DrainReach", "Release")):
            with self.subTest(model=model, fault=fault):
                trace = check.check(self.jar, model, fault, self.reports)
                self.assertEqual(last, trace.actions[-1])
                before, after = trace.states[-2:]
                if fault in ("NoCheck", "NoRecheck"):
                    self.assertFalse(before["closing"])
                    self.assertEqual("empty" if fault == "NoCheck" else "worker", before["owner"])
                    self.assertEqual("done", after["worker"])
                if fault in ("FirstRefusal", "PublishAnyway"):
                    self.assertEqual("refuse", before["permission"])
                    self.assertEqual("worker" if fault == "FirstRefusal" else "full", after["owner"])
                if fault == "NoAnswer":
                    self.assertTrue(before["allow"])
                    self.assertEqual("outage", before["first"])
                    self.assertEqual("none", after["visit"])
                if fault == "DrainReach":
                    self.assertIn("Warm", trace.actions)
                    self.assertIn("FailParent", trace.actions)
                    self.assertIn("Drain", trace.actions)

    def test_permission_and_verdict_controls_reach_the_decision_they_challenge(self):
        for model, fault, last in (
                ("PinRoute", "AcceptRetry", "Build True False"), ("PinRoute", "Erase", "Observe key"),
                ("PinRoute", "Permit", "Decide"), ("PinRoute", "Early", "Decide"), ("PinRoute", "Block", "Decide"),
                ("CoreDemand", "Poll", "Check"), ("CoreDemand", "Stale", "Reserve"), ("CoreDemand", "Ignore", "Commit"),
                ("CoreDemand", "Leak", "Commit"), ("CoreDemand", "Shutdown", "Commit"), ("CoreDemand", "Drain", "Drain")):
            with self.subTest(model=model, fault=fault):
                trace = check.check(self.jar, model, fault, self.reports)
                self.assertEqual(last, trace.actions[-1])
                if fault == "Stale":
                    self.assertLess(trace.actions.index("Check"), trace.actions.index("Claim"))
                if fault == "Shutdown":
                    self.assertIn("Close", trace.actions)
                    self.assertIn("Recheck", trace.actions)

    def test_pool_witnesses_require_the_overlap_they_describe(self):
        schedules = (
            ("PoolCallbackJoin", "LateReach", "Request", "ChoosePool"),
            ("PoolCallbackJoin", "AsyncReach", "Request", "ChoosePool"),
            ("PoolRetirement", "RegistrationReach", "CancelView", "Publish"),
            ("PoolRetirement", "DisposalReach", "CancelView", "Acknowledge"),
        )
        for model, case, first, last in schedules:
            with self.subTest(case=case):
                trace = check.check(self.jar, model, case, self.reports)
                self.assertIn(last, trace.actions)
                self.assertLess(trace.actions.index(first), trace.actions.index(last))

    def test_no_physical_close_can_join_its_own_publication(self):
        blocked = check.check(self.jar, "PoolCallbackJoin", "UnguardedPublication", self.reports)
        self.assertEqual("waiting", blocked.states[-1]["observer"])
        self.assertEqual("terminating", blocked.states[-1]["shutdown"])
        self.assertIsNone(check.check(self.jar, "PoolCallbackJoin", "Publication", self.reports))

    def test_failing_disposal_cannot_remove_the_only_shutdown_worker(self):
        lost = check.check(self.jar, "PoolRetirement", "CallbackFailure", self.reports)
        self.assertIn("FailDisposal", lost.actions)
        self.assertEqual("lost", lost.states[-1]["cleanup"])
        done = check.check(self.jar, "PoolRetirement", "FailureReach", self.reports)
        self.assertEqual("failed", done.states[-1]["lease"])
        self.assertEqual("done", done.states[-1]["view"])

    def test_abort_during_handoff_and_after_acceptance_are_independent(self):
        early = check.check(self.jar, "LeasePickup", "ReadAfterDisposal", self.reports)
        self.assertEqual(["Stop", "Dispose", "ReadObject"], early.actions)
        self.assertTrue(early.states[-1]["tracked"])
        late = check.check(self.jar, "LeasePickup", "Reused", self.reports)
        self.assertEqual("ACCEPTED", late.states[-1]["receipt"])
        self.assertEqual("same", late.states[-1]["borrower"])
        self.assertIn(late.states[-1]["stopAt"], {"entered", "received"})
        self.assertIsNone(check.check(self.jar, "LeasePickup", "Safe", self.reports))
        accepted = check.check(self.jar, "LeasePickup", "AcceptedReach", self.reports)
        self.assertLess(accepted.actions.index("Accept"), accepted.actions.index("Stop"))
        self.assertEqual("fresh", accepted.states[-1]["borrower"])
        self.assertEqual("success", accepted.states[-1]["outcome"])

    def test_any_initializer_owes_exactly_one_registration_outcome(self):
        recursive = check.check(self.jar, "PoolRegistration", "Recursive", self.reports)
        self.assertIn("Reenter", recursive.actions)
        for case in ("MissedOpening", "StaleKey"):
            with self.subTest(case=case):
                trace = check.check(self.jar, "PoolRegistration", case, self.reports)
                self.assertIn("CancelPublisher", trace.actions)
                self.assertIn("ClaimSelected", trace.actions)
        self.assertIsNone(check.check(self.jar, "PoolRegistration", "Safe", self.reports))

    def test_pool_callbacks_cannot_decide_from_current_route_or_live_send_counts(self):
        later = check.check(self.jar, "PoolCallbackJoin", "Snapshot", self.reports)
        self.assertLess(later.actions.index("Request"), later.actions.index("ChoosePool"))
        self.assertEqual("waiting", later.states[-1]["observer"])
        self.assertEqual("running", later.states[-1]["phase"]["otherSend"])
        reciprocal = check.check(self.jar, "PoolCallbackJoin", "Joining", self.reports)
        self.assertEqual("terminating", reciprocal.states[-1]["shutdown"])
        self.assertEqual("waiting", reciprocal.states[-1]["reverse"])
        self.assertEqual("done", reciprocal.states[-1]["phase"]["otherSend"])
        self.assertIsNone(check.check(self.jar, "PoolCallbackJoin", "Protected", self.reports))

    def test_pool_shutdown_requires_a_worker_even_if_the_last_view_was_cancelled(self):
        lost = check.check(self.jar, "PoolRetirement", "Cancelled", self.reports)
        self.assertIn("CancelView", lost.actions)
        self.assertEqual("lost", lost.states[-1]["cleanup"])
        early = check.check(self.jar, "PoolRetirement", "Early", self.reports)
        self.assertEqual("checking", early.states[-1]["allocator"])
        self.assertIsNone(check.check(self.jar, "PoolRetirement", "Progress", self.reports))

    @classmethod
    def setUpClass(cls):
        cls.jar = check.checker(None)
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.reports = Path(work.name)

    def test_blocking_close_supplies_only_the_circumstances_for_async_close(self):
        for topology in ("borrowed", "retry"):
            with self.subTest(topology=topology):
                case = cases()["close-" + topology + "-async"]
                trace = check.check(self.jar, *case.source.split("-"), self.reports)
                self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                self.assertEqual("async", case.profile.constants["CloseMode"])
                expected = ["queued", "pending"]
                if topology == "retry":
                    expected.append("pending")
                self.assertEqual([expected + ["closed"]], histories(self.jar, case, self.reports))
                without_admission = Trace(trace.states, trace.actions[1:], trace.loop)
                with self.assertRaises(ValueError):
                    from_trace(case, without_admission)

    def test_unrelated_progress_does_not_hide_the_wait(self):
        trace = check.check(self.jar, "ExecutionDependencies", "Busy", self.reports)
        self.assertEqual("cycle", trace.loop["kind"])
        self.assertEqual("Other", trace.loop["action"])
        self.assertEqual("waiting", trace.states[-1]["observer"])

    def test_close_at_each_retry_boundary_keeps_the_provider_alive(self):
        for variant, stage in (("timer", "timer"), ("due", "due"), ("async", "queued")):
            with self.subTest(stage=stage):
                case = cases()["close-retry-" + variant]
                self.assertEqual([[stage, "pending", "pending", "closed"]], histories(self.jar, case, self.reports))

    def test_an_independent_rule_detects_lost_ownership_and_premature_close(self):
        lost = check.check(self.jar, "ExecutionDependencies", "LostOwner", self.reports)
        self.assertEqual("usingB", lost.states[-1]["phase"]["otherSend"])
        early = check.check(self.jar, "ExecutionDependencies", "EarlyReturn", self.reports)
        self.assertEqual("returned", early.states[-1]["observer"])
        self.assertNotEqual("closed", early.states[-1]["shutdown"])

    def test_a_worker_can_still_be_owed_after_logical_drain(self):
        trace = check.check(self.jar, "ExecutionDependencies", "TerminationReach", self.reports)
        self.assertEqual("terminating", trace.states[-1]["shutdown"])
        self.assertEqual("reporting", trace.states[-1]["phase"]["observed"])

    def test_last_worker_cannot_be_promised_twice(self):
        for name in ("PerTarget", "Split", "Leaked", "CountOnly"):
            with self.subTest(control=name):
                trace = check.check(self.jar, "SharedClose", name, self.reports)
                self.assertTrue(trace.actions)

    def test_failed_cleanup_launch_has_a_defined_retry(self):
        broken = check.check(self.jar, "BatchCleanupLaunch", "LostFailure", self.reports)
        self.assertEqual(["Claim", "Reject"], broken.actions)
        self.assertEqual("pending", broken.states[-1]["first"])
        witness = check.check(self.jar, "BatchCleanupLaunch", "Reach", self.reports)
        self.assertEqual("failed", witness.states[-1]["first"])
        self.assertEqual("running", witness.states[-1]["phase"])
        self.assertEqual("refused", witness.states[-1]["launcher"])
        self.assertIsNone(check.check(self.jar, "BatchCleanupLaunch", "Progress", self.reports))

    def test_java_restrictions_remove_only_the_impossible_waits(self):
        for control, accurate in (("MissingGuard", "Self"), ("WrongExecutor", "Independent")):
            with self.subTest(control=control):
                trace = check.check(self.jar, "ExecutionDependencies", control, self.reports)
                self.assertEqual("waiting", trace.states[-1]["observer"])
                self.assertEqual("stutter", trace.loop["kind"])
                self.assertIsNone(check.check(self.jar, "ExecutionDependencies", accurate, self.reports))

    def test_replay_paths_include_the_guard_and_a_genuinely_busy_independent_worker(self):
        rejected = check.check(self.jar, "ExecutionDependencies", "GuardReach", self.reports)
        self.assertEqual("rejected", rejected.states[-1]["observer"])
        self.assertEqual("open", rejected.states[-1]["shutdown"])
        overlap = check.check(self.jar, "ExecutionDependencies", "DrainReach", self.reports)
        self.assertEqual("waiting", overlap.states[-1]["observer"])
        self.assertEqual("B", overlap.states[-1]["executorB"])
        self.assertIn(overlap.states[-1]["phase"]["otherSend"], ("running", "reporting"))


class WaitContractTest(unittest.TestCase):
    def test_shared_scenarios_cannot_cover_a_different_wait(self):
        for wait, replacement in (("timer", ["probe-session"]), ("timer", ["close-retry-async"]),
                                  ("timer", ["close-retry-timer", "close-retry-timer"]),
                                  ("retry", ["close-retry-async", "close-accepted"]), ("handoff", ["close-idle"])):
            with self.subTest(wait=wait, replacement=replacement):
                catalog = wait_contracts.read()
                catalog["waits"][wait]["evidence"] = replacement
                with self.assertRaisesRegex(ValueError, wait):
                    wait_contracts.verify_handoffs(catalog["waits"], cases())

    def test_each_wait_needs_its_own_scenarios_even_if_other_waits_still_use_them(self):
        registry = cases()
        original = wait_contracts.read()["waits"]
        for name in ("observer", "drain", "termination", "turn", "retry", "timer", "handoff"):
            for key in original[name]["evidence"]:
                others = [item for item in original[name]["evidence"] if item != key]
                for replacement in (others, others + ["probe-reply"], others + [key, key]):
                    with self.subTest(wait=name, lost=key, replacement=replacement):
                        changed = {**original, name: {**original[name], "evidence": replacement}}
                        with self.assertRaisesRegex(ValueError, name):
                            wait_contracts.verify_handoffs(changed, registry)
        misplaced = {**original, "session-snapshot": {**original["session-snapshot"], "evidence": ["probe-reply"]}}
        with self.assertRaisesRegex(ValueError, "session-snapshot"):
            wait_contracts.verify_handoffs(misplaced, registry)

    def test_each_probe_and_listener_schedule_belongs_to_its_own_wait(self):
        registry = cases()
        original = wait_contracts.read()["waits"]
        waits = ("connection-check", "listener-offer")
        # Keep the global union when moving an example. In particular all four
        # entered, empty and sibling examples belong to the listener.
        for source, target in (waits, waits[::-1]):
            own, other = (original[name]["evidence"] for name in (source, target))
            for key in own:
                rest = [item for item in own if item != key]
                for change, left, right in (
                        ("missing", rest, other), ("duplicate", own + [key], other),
                        ("extra", own, other + [key]), ("moved", rest, other + [key]),
                        ("swapped", rest + other[:1], other[1:] + [key])):
                    with self.subTest(wait=source, case=key, change=change):
                        changed = {**original, source: {**original[source], "evidence": left},
                                   target: {**original[target], "evidence": right}}
                        with self.assertRaisesRegex(ValueError, key):
                            wait_contracts.verify_handoffs(changed, registry)
            with self.subTest(wait=source, foreign="shared"):
                extras = {**original[source], "evidence": own + ["close-owner"]}
                with self.assertRaisesRegex(ValueError, "close-owner"):
                    wait_contracts.verify_handoffs({**original, source: extras}, registry)

    def test_new_replays_follow_the_registered_driver_independently_of_their_names(self):
        registry = cases()
        original = wait_contracts.read()["waits"]
        for template in ("probe-normal", "probe-session", "probe-nested-capture", "diagnostic-own-lease", "publication-empty"):
            new = replace(registry[template], id="another-example")
            extended = {**registry, new.id: new}
            owner = "listener-offer" if template == "publication-empty" else "connection-check"
            with self.subTest(driver=new.profile.driver):
                with self.assertRaisesRegex(ValueError, owner + ".*" + new.id):
                    wait_contracts.verify_handoffs(original, extended)
                reordered = [new.id, *reversed(original[owner]["evidence"])]
                changed = {**original, owner: {**original[owner], "evidence": reordered}}
                wait_contracts.verify_handoffs(changed, extended)

    def test_moving_a_declaration_preserves_the_digest_but_loses_the_wait(self):
        registry = cases()
        original = wait_contracts.read()["waits"]
        for wait, anchors in {
            "connection-check": original["connection-check"]["sources"],
            "listener-offer": original["listener-offer"]["sources"],
            "session-snapshot": ("MailerImpl.releaseSessionOwnership", "RehearsalSessionContext.freezeForShutdown"),
            "drain": ("MailerImpl.closeAsync", "MailSendOperations.shutdown", "MailSendOperations.finished"),
        }.items():
            for anchor in anchors:
                with self.subTest(wait=wait, moved=anchor):
                    changed = wait_contracts.read()["waits"]
                    changed[wait]["sources"].remove(anchor)
                    changed["timer"]["sources"].append(anchor)
                    with self.assertRaisesRegex(ValueError, wait + ".*" + anchor):
                        wait_contracts.verify_handoffs(changed, registry)

    def test_all_live_session_lookups_and_capture_participate_in_the_wait_review(self):
        for anchor in ("MailSendOperations.whileReadingSessionSettings", "SessionPropertyReader.read",
                       "DeliveryRoute.capture", "DeliveryRoute.captureRoutes", "MailerImpl.intendedEnvelope",
                       "RehearsalSessionContext.captureProperties", "SessionPropertyObservation.snapshot",
                       "AngusWriteTimeoutScheduler.isolateProbe", "AngusSocketFactory.rebind", "AngusSocketFactory.forProbe",
                       "ProbeInterruption.read", "ProbeInterruption.requireActiveSetup",
                       "ProbeSessionSettings.verify", "ProbeSessionSettings.verifyDestination", "ProbeSessionSettings.requireSameSetting",
                       "ProbeInterruption.replace", "ProbeInterruption.verifySetup", "SmtpConnectionProbe.prepareConnector",
                       "ProbeSessionSettings.reportEndpoint", "SmtpConnectionProbe.finishConnection",
                       "PinnedConnection.hooksIntact", "PinnedConnection.verifyTlsSettings",
                       "AngusServerPublicKeyVerifier.fingerprint", "ServerPublicKeyPins.fingerprint", "ProbeInterruption.readKey",
                       "SessionBasedEmailToMimeMessageConverter.verifySelectedSession",
                       "ConnectionPropertyValues.visibleValue", "LockedSmtpConfiguration.verifySelected",
                       "LockedSmtpConnectionRequirements.verifySession", "MailerSessionSettings.transportStrategy",
                       "AngusSmtpConnectionProbeAdapter.createTransport", "ProbeInterruption.observe",
                       "AngusSocketFactory.find", "ProbeEnvelopeCommands.resolveSender",
                       "ProbeInterruption.readWhileActive", "AngusSmtpConnectionProbeAdapter.isolateTlsFactory",
                       "AngusProbeTransport.protocolConnect", "AngusProbeTransport.releaseConnectionResources",
                       "AngusSocketFactory.createSocket", "AngusSocketFactory.verifyPhysicalSocket", "AngusSocketFactory.disposeFailedSocket",
                       "AngusSocketFactory.createDirectPhysicalSocket", "AngusSocketFactory.createDefaultPhysicalSocket",
                       "AngusSocketFactory.selectedLegacyFactory", "AngusSocketFactory.legacyFactory",
                       "AngusSocketFactory.createUnconnectedSocket", "AngusSocketFactory.socksSocket", "AngusSocketFactories.resolveFactory",
                       "AngusSocketFactories.resolveLegacyFactory", "AngusSocketFactories.invokeFactory",
                       "AngusSocketFactories.loadFactoryClass", "AngusSslSocketFactory.forProbe", "AngusSslSocketFactory.create",
                       "AngusSslSocketFactory.activeDelegate", "AngusSslSocketFactory.delegate", "AngusSslSocketFactory.isServerTrusted",
                       "AngusSslSocketFactory.closeFailedSocket", "AngusProbeTlsObserver.peerIdentities",
                       "AuthenticatedSocksSocketProvider.wrap", "AuthenticatedSocksSocketProvider.observe",
                       "AuthenticatedSocksSocketProvider.requireActiveSetup", "SocksSocket.providerFor", "SocksSocket.connect",
                       "SocksSocket.establishTunnel", "SocksSocket.connectToProxy", "SocksSocket.negotiateTunnel",
                       "SocksSocket.publishDestination", "SocksSocket.requireActiveSetup", "SocksSocket.observeInterruption",
                       "SocksSocket.observe", "SocksSocket.prepareReplyRead", "SocksSocket.withinBudget", "SocksSocket.writeRequest",
                       "SocksSocket.closeAfterFailure", "SocksSocket.close", "SocksAuthenticationHelper.shouldAuthenticate",
                       "SocksAuthenticationHelper.performUserPasswordAuthentication", "SocksCommandSender.send",
                       "SocksCommandSender.checkServerReply", "AngusProbeTransport.close", "AngusProbeTransport.recordFailure",
                       "AngusProbeTransport.startTLS", "AngusSslSocketFactory.checkSelectedFactory", "ProbeInterruption.stoppedSetup"):
            with self.subTest(anchor=anchor):
                catalog = wait_contracts.read()
                catalog["waits"]["connection-check"]["sources"].remove(anchor)
                with self.assertRaisesRegex(ValueError, anchor):
                    wait_contracts.verify(catalog)

    def test_a_credential_guard_or_pickup_cannot_disappear(self):
        for key, missing in (("MailSendOperations.whileReadingSessionSettings", "java/lang/ThreadLocal.remove"),
                             ("DeliveryRoute.capture", "MailSendOperations.whileReadingSessionSettings"),
                             ("RehearsalSessionContext.captureProperties", "MailSendOperations.whileReadingSessionSettings"),
                             ("MailerImpl.intendedEnvelope", "RehearsalSessionContext.capture"),
                             ("MailSendOperations.rejectNestedConnectionCheck", "org/simplejavamail/api/internal/batchsupport/PoolLeaseScope.isActive"),
                             ("MailSendOperations.rejectNestedConnectionCheck", "org/simplejavamail/api/internal/batchsupport/PoolCallbackScope.isActive"),
                             ("SmtpProbeRequest$Interruption.read", "observe"),
                             ("MailerImpl.withConnectionCheck", "SmtpProbeRequest$Interruption.observe"),
                             ("SmtpConnectionProbe.connect", "checkInterrupted"),
                             ("SmtpConnectionProbe.connect", "credentialFailure"),
                             ("MailSendExecutor$ConnectionCheck.run", "claim"),
                             ("MailSendExecutor$ConnectionCheck.workerUnavailable", "claim")):
            with self.subTest(key=key, missing=missing):
                decisions = {name: calls.split() for name, calls in handoff_checks.DECISIONS.items()}
                decisions[key].remove(missing)
                with self.assertRaises(ValueError):
                    handoff_checks.check_decisions(decisions)

    def test_compiled_waits_include_implicit_locks_and_helper_calls(self):
        output = """final class org.simplejavamail.mailer.internal.MailSendOperations {
  private synchronized boolean enter(boolean);
    Code:
       0: aload_0
       1: invokevirtual #1                  // Method isClosing:()Z
       4: monitorenter
       5: invokestatic #2                   // Method another/Owner.await:()V
       8: invokeinterface #3,  1            // InterfaceMethod java/util/concurrent/Future.get:()Ljava/lang/Object;
      13: monitorexit
      14: ireturn
}
"""
        self.assertEqual({"MailSendOperations.enter": ["synchronized", "isClosing", "monitor",
                                                       "another/Owner.await", "java/util/concurrent/Future.get"]},
                         handoff_checks.read_decisions(output))

    def test_a_missing_operation_scope_cannot_hide_behind_the_later_exchange(self):
        # The normal exchange and the earlier interruption check both invoke application code.
        for method, first, second in (
                ("MailerImpl.withConnectionCheck", "MailSendOperations.withinOperation", "ensureConnectionTestAllowed"),
                ("MailerImpl.withOpenConnection", "MailSendOperations.withinOperation",
                 "SendMailsWithOpenConnectionClosure.runOpenConnectionCallback"),
                ("MailSendOperation.reportUnstarted", "withinParticipants", None)):
            with self.subTest(method=method):
                decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
                self.assertIn(method, decisions)
                if second:
                    calls = decisions[method]
                    self.assertIn(second, calls[calls.index(first) + 1:])
                decisions[method].remove(first)
                with self.assertRaisesRegex(ValueError, method):
                    handoff_checks.check_decisions(decisions)

    def test_both_exits_from_pool_permission_and_both_probe_reads_are_reviewed(self):
        for method, call, count in (
                ("DestinationConnectionObserver.isBackgroundConnectionAllowed", "ConnectionRecovery.allowsBackgroundConnections", 1),
                ("PinnedConnection.allowsBackgroundSetup", "org/simplejavamail/api/internal/batchsupport/PoolCallbackScope.close", 2),
                ("ProbeSessionSettings.verifyDestination", "SmtpProbeRequest$Interruption.read", 5),
                ("ProbeSessionSettings.captureSettings", "SmtpProbeRequest$Interruption.read", 2),
                ("SmtpConnectionProbe.prepareConnector", "SmtpConnectionProbe$ProbeConnector.verifySetup", 1),
                ("SmtpConnectionProbe$ProbeConnector.verifySetup", "ProbeSessionSettings.verify", 1),
                ("MailerImpl.preparePoolRegistration", "org/simplejavamail/internal/modules/BatchModule.prepareRegistration", 1),
                ("MailerImpl$ConstructionAttempt.activatePools", "org/simplejavamail/internal/modules/BatchModule$PreparedRegistration.activate", 1),
                ("MailerImpl$ConstructionAllowance.standalone", "java/util/concurrent/ExecutorService.shutdown", 1),
                ("MailerImpl.construct", "MailerImpl$ConstructionAttempt.activatePools", 1),
                ("MailerImpl$ConstructionAttempt.rollback", "MailerImpl$ConstructionAllowance.retireResources", 1),
                ("ProbeSessionSettings.requireSameSetting", "ConnectionPropertyValues.visibleValue", 1)):
            with self.subTest(method=method):
                decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
                self.assertEqual(count, decisions[method].count(call))
                decisions[method].remove(call)
                with self.assertRaisesRegex(ValueError, "Review waits"):
                    handoff_checks.check_decisions(decisions)

    def test_a_new_wait_after_a_check_requires_review_even_if_source_digests_are_current(self):
        method = "MailerImpl.withConnectionCheck"
        original = handoff_checks.DECISIONS[method].split()
        for change in ("monitor", "AnotherOwner.acquire", "java/util/concurrent/Future.get"):
            with self.subTest(change=change):
                decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
                decisions[method].insert(original.index("MailSendOperations.withinOperation"), change)
                with self.assertRaisesRegex(ValueError, method):
                    handoff_checks.check_decisions(decisions)

    def test_early_permission_check_and_synchronized_getter_both_require_review(self):
        decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
        key = "MailerImpl.withConnectionCheck"
        order = decisions[key]
        order.remove("MailSendOperations.tryOpenScope")
        order.insert(order.index("MailSendOperations.withinOperation"), "MailSendOperations.tryOpenScope")
        with self.assertRaisesRegex(ValueError, key):
            handoff_checks.check_decisions(decisions)
        decisions[key] = handoff_checks.DECISIONS[key].split()
        decisions["MailSendAdmission.isClosed"] = ["synchronized"]
        with self.assertRaisesRegex(ValueError, "MailSendAdmission.isClosed"):
            handoff_checks.check_decisions(decisions)

    def test_independent_lifetime_evidence_cannot_move_to_another_wait(self):
        registry = cases()
        waits = wait_contracts.read()["waits"]
        # The other wait may already use the same operation or start using it during review.
        # Neither an unchanged Java file nor another method of its class can replace this link.
        for name, other, anchor in (
                ("observer", "termination", "MailSendExecutor.isCurrentWorker"),
                ("observer", "termination", "MailerImpl.checkBlockingClose"),
                ("observer", "termination", "WorkerCloseWaits.wouldWaitForCaller"),
                ("drain", "termination", "MailerImpl.withOpenConnection"),
                ("drain", "session-snapshot", "MailConnectionRoute.withCurrentMember"),
                ("drain", "handoff", "MailSendOperations.begin"),
                ("drain", "observer", "MailSendOperation.reportUnstarted"),
                ("observer", "termination", "WorkerCloseWaits.reserve"),
                ("observer", "termination", "WorkerCloseWaits.close"),
                ("observer", "termination", "WorkerCloseWaits.wouldTakeLastWorker"),
                ("observer", "drain", "MailSendObserverNotifier.notifyCompletion"),
                ("observer", "drain", "MailSendOperations.beginBorrowerClose"),
                ("observer", "retry", "MailSendOperations.updateRetryDemand"),
                ("termination", "drain", "MailerImpl.drainExecutorAndCloseConnectionPools"),
                ("drain", "retry", "RoutedConnectionScope.closeDelegatedScopes"),
                ("session-snapshot", "drain", "MailerImpl.claimSessionOwnership"),
                ("session-snapshot", "connection-check", "SessionPropertyObservation.snapshot"),
                ("connection-check", "drain", "MailSendOperations.enter"),
                ("turn", "timer", "MailSendExecutor.finishTurn"),
                ("timer", "retry", "MailSendRetryCoordinator.signalReady"),
                ("timer", "retry", "MailSendRetryCoordinator.awaitReadyTicket"),
                ("retry", "handoff", "MailSendOperation.resume"),
                ("handoff", "retry", "MailSendOperation.releaseRetryTicket"),
                ("batch-drain", "batch-handoff", "BatchTransportExecutor.awaitAcceptedWork"),
                ("batch-handoff", "batch-drain", "BatchTransportExecutor.rejectUnstarted"),
                ("batch-cleanup-launch", "pool-callback", "BatchTransportExecutor.close"),
                ("pool-publication", "pool-retirement", "BatchTransportEngine.registerPool"),
                ("pool-publication", "batch-drain", "BatchTransportExecutor.requireIndependentClusterAccess"),
                ("pool-retirement", "batch-drain", "BatchTransportEngine.shutdown"),
                ("pool-callback", "connection-check", "PoolCallbackScope.isActive"),
                ("lease-pickup", "pool-callback", "MailSendControl.close"),
                ("lease-pickup", "connection-check", "AcquiredMailTransport.returnUnhandedLease"),
                ("rate-turn", "rate-reentry", "MailSendRateLimiter.waitForEarlierRequest"),
                ("rate-reentry", "rate-turn", "MailSendRateLimiter.waitForEarlierRequest"),
                ("pool-room", "rate-reentry", "BatchTransportEngine.awaitCapacity"),
                ("retained-lease", "pool-room", "RoutedConnectionScope.tryReplacement"),
                ("listener-offer", "listener-refresh", "CapacityDispatcher.offerNext"),
                ("listener-refresh", "listener-offer", "PoolCapacityWatch.deliverRecheck"),
                ("daemon-admission", "daemon-shutdown", "DaemonServer.releaseOwnership"),
                ("daemon-registry", "daemon-shutdown", "DaemonMailerRegistry.completeClose"),
                ("daemon-shutdown", "daemon-admission", "DaemonServer.retireMailerRegistry"),
                ("progress-dispatch", "observer", "MailSendProgressDispatcher.acknowledge")):
            with self.subTest(wait=name, other=other, anchor=anchor):
                own = waits[name]["sources"].copy()
                shared = sorted(set(waits[other]["sources"]) | {anchor})
                changed = {**waits, name: {**waits[name], "sources": own},
                           other: {**waits[other], "sources": shared}}
                wait_contracts.verify_handoffs(changed, registry)
                own.remove(anchor)
                with self.assertRaisesRegex(ValueError, name + ": missing " + anchor):
                    wait_contracts.verify_handoffs(changed, registry)
                own.append(anchor)
                wait_contracts.verify_handoffs(changed, registry)

    def test_reading_the_saved_stop_cannot_resample_the_worker(self):
        decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
        saved = "SmtpProbeRequest$Interruption.wasObserved"
        self.assertIn(saved, decisions)
        decisions[saved] = ["java/lang/Thread.isInterrupted"]
        with self.assertRaisesRegex(ValueError, "wasObserved"):
            handoff_checks.check_decisions(decisions)
        decisions[saved] = []
        calls = decisions["DeliveryRoute.probe"]
        calls.remove(saved)
        calls.insert(0, saved)
        with self.assertRaisesRegex(ValueError, "DeliveryRoute.probe"):
            handoff_checks.check_decisions(decisions)

    def test_initiator_release_must_precede_the_aggregate_interrupt_check(self):
        decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
        key = "SmtpProbeRequest.all"
        decisions[key].remove("SmtpProbeRequest$Interruption.observe")
        decisions[key].insert(0, "SmtpProbeRequest$Interruption.observe")
        with self.assertRaisesRegex(ValueError, key):
            handoff_checks.check_decisions(decisions)
        decisions[key] = handoff_checks.DECISIONS[key].split()
        decisions["MailerImpl.inspectAllRoutes"].remove("MailSendOperations$Scope.close")
        with self.assertRaisesRegex(ValueError, "MailerImpl.inspectAllRoutes"):
            handoff_checks.check_decisions(decisions)

    def test_a_green_replay_at_one_wait_cannot_cover_another_wait(self):
        for wait, name in (("connection-check", "diagnostic-own-lease"),
                           ("connection-check", "diagnostic-busy-turn"),
                           ("connection-check", "diagnostic-last-place"),
                           ("connection-check", "diagnostic-spare-place"),
                           ("connection-check", "probe-capture"),
                           ("connection-check", "probe-session"),
                           ("connection-check", "probe-nested-capture"),
                           ("connection-check", "probe-close-initiator"),
                           ("connection-check", "probe-close-stage"),
                           ("connection-check", "probe-close-member"),
                           ("connection-check", "probe-address"),
                           ("connection-check", "probe-prepared"),
                           ("connection-check", "probe-support"),
                           ("connection-check", "probe-local-continue"),
                           ("connection-check", "probe-admission-interrupt"),
                           ("connection-check", "probe-before-token"),
                           ("connection-check", "probe-token-source"),
                           ("connection-check", "probe-token-failure"),
                           ("connection-check", "probe-before-connect"),
                           ("connection-check", "probe-invalid-interrupted"),
                           ("connection-check", "probe-invalid-continue"),
                           ("connection-check", "probe-setup-interrupted"),
                           ("connection-check", "probe-setup-continue"),
                           ("connection-check", "probe-rejected"),
                           ("connection-check", "probe-inline"),
                           ("connection-check", "probe-normal"),
                           ("connection-check", "probe-drain"),
                           ("connection-check", "probe-return"),
                           ("connection-check", "probe-finish"),
                           ("connection-check", "probe-stop-peer"),
                           ("connection-check", "probe-visit-peer"),
                           ("connection-check", "probe-admitted-retirement"),
                           ("listener-offer", "publication-install-close")):
            with self.subTest(case=name):
                catalog = wait_contracts.read()
                catalog["waits"][wait]["evidence"].remove(name)
                catalog["waits"]["timer"]["evidence"].append(name)
                with self.assertRaisesRegex(ValueError, name):
                    wait_contracts.verify(catalog)

    def test_drain_after_admission_requires_the_shutdown_actor(self):
        registry = cases()
        drain = registry["probe-drain"]
        registry[drain.id] = replace(drain, inputs=registry["probe-normal"].inputs)
        with self.assertRaisesRegex(ValueError, "probe-drain"):
            wait_contracts.verify_handoffs(wait_contracts.read()["waits"], registry)

    def test_handoff_and_retirement_need_their_own_java_witnesses(self):
        for wait, suite in (("handoff", "MailSendInitialHandoffTest"), ("handoff", "MailSendReportFirstTest"),
                            ("handoff", "MailSendStartupHandoffTest"), ("handoff", "MailSendPeerStartupTest"),
                            ("handoff", "MailSendRetryHandoffTest"),
                            ("pool-retirement", "PoolIdleExpiryTest")):
            with self.subTest(wait=wait, suite=suite):
                catalog = wait_contracts.read()
                self.assertIn(suite, catalog["waits"][wait].get("java", []))
                catalog["waits"][wait]["java"].remove(suite)
                with self.assertRaisesRegex(ValueError, wait):
                    wait_contracts.verify(catalog)

    def test_an_extra_java_wait_needs_its_own_model_schedule(self):
        catalog = wait_contracts.read()
        catalog["waits"]["connection-check"]["sources"].remove("MailSendOperations.enter")
        with self.assertRaisesRegex(ValueError, "MailSendOperations.enter"):
            wait_contracts.verify(catalog)

    def test_java_owners_include_helper_calls_outside_the_compiled_projection(self):
        anchors = {
            "connection-check": "SessionBasedEmailToMimeMessageConverter.verifySelectedSession",
            "pool-retirement": "PoolSettings.expirationPolicy",
            "handoff": "MailSendExecutor.claimExit MailSendExecutor.start MailSendExecutor.retireStrandedTasks "
                       "MailSendOperation.readOperation MailSendOperation.finishRejectedAdmission MailSendOperation.rejectTurn "
                       "MailSendOperation.releaseRetryTicket MailSendAdmission.leftExecutor",
        }
        sources = wait_contracts.read()["waits"]
        for wait, declarations in anchors.items():
            with self.subTest(wait=wait):
                self.assertLessEqual(set(declarations.split()), set(sources[wait]["sources"]))

    def test_worker_must_read_the_turn_before_competing_for_the_send(self):
        catalog = wait_contracts.read()
        catalog["waits"]["handoff"]["sources"].remove("MailSendOperation.readOperation")
        with self.assertRaisesRegex(ValueError, "MailSendOperation.readOperation"):
            wait_contracts.verify(catalog)

    def test_pin_replay_mapping_requires_the_actual_effect_and_owner(self):
        registry = cases()
        for name, changes in (
                ("core-demand-final", {"last": registry["core-demand-close"].profile.actions["first"]}),
                ("core-demand-close", {"first": ("callback", [("Check", "worker")])}),
                ("pin-route-strict", {"dispose": ("", [("Decide", None)]), "route": ("visit", [("Dispose", "visit")])}),
                ("pin-route-permitted", {"route": ("visit", [])}),
                ("pin-route-outage", {"route": ("result", [("Decide", "visit")])})):
            case = registry[name]
            profile = replace(case.profile, actions={**case.profile.actions, **changes})
            with self.subTest(case=name, changes=changes), self.assertRaisesRegex(ValueError, name):
                wait_contracts.verify_pin_waits({**registry, name: replace(case, profile=profile)})
        for name in ("core-demand-final", "pin-route-permitted"):
            case = registry[name]
            for field, value in (("suite", "OtherTest"), ("actors", ("someone",)), ("driver", "other"),
                                 ("spec", replace(case.profile.spec, model="Other"))):
                profile = replace(case.profile, **{field: value})
                with self.subTest(case=name, field=field), self.assertRaisesRegex(ValueError, name):
                    wait_contracts.verify_pin_waits({**registry, name: replace(case, profile=profile)})

    def test_pin_and_permission_regressions_cannot_be_substituted(self):
        for wait, suite, evidence, anchor in (
                ("session-snapshot", "SessionApplicationContractTest", None, "ValidatedConnectionPlan.verifyClaimedBaseline"),
                ("pool-callback", "CoreDemandTest", "core-demand-final", "PinnedConnection.allowsBackgroundSetup"),
                ("connection-check", "PinRouteTest", "pin-route-permitted", "AngusSocketFactories.requireCompatibleFallback"),
                ("daemon-registry", "CliSelectedMailerProfileTest", None, "DaemonStartupConfiguration.captureDeclarations")):
            for field, value in (("evidence", evidence), ("java", suite), ("sources", anchor)):
                if not value:
                    continue
                with self.subTest(wait=wait, field=field):
                    catalog = wait_contracts.read()
                    items = catalog["waits"][wait][field]
                    items[items.index(value)] = items[0] if items[0] != value else items[1]
                    with self.assertRaisesRegex(ValueError, wait):
                        wait_contracts.verify(catalog)

    def test_daemon_waits_keep_their_own_replay_and_java_evidence(self):
        for wait, suite, evidence, anchor in (
                ("daemon-admission", "RequestLedgerTest", "daemon-admission-shared", "DaemonServer.admitApplicationRequest"),
                ("daemon-registry", "DaemonMailerRegistryShutdownTest", "registry-blocked", "DaemonMailerRegistry.freezeForShutdown"),
                ("daemon-shutdown", "DaemonShutdownRelayTest", "daemon-shutdown-jvm", "DaemonServer.awaitOwnedWorkAndCleanup")):
            for field, value in (("evidence", evidence), ("java", suite), ("sources", anchor)):
                with self.subTest(wait=wait, field=field):
                    catalog = wait_contracts.read()
                    catalog["waits"][wait][field].remove(value)
                    if field == "evidence":
                        catalog["waits"]["timer"]["evidence"].append(value)
                    with self.assertRaisesRegex(ValueError, wait):
                        wait_contracts.verify(catalog)

    def test_daemon_replays_cannot_be_duplicated_under_an_unrelated_wait(self):
        for destination in ("daemon-admission", "daemon-registry", "timer"):
            with self.subTest(destination=destination):
                catalog = wait_contracts.read()
                catalog["waits"][destination]["evidence"].append("daemon-admission-shared")
                with self.assertRaisesRegex(ValueError, destination):
                    wait_contracts.verify(catalog)

    def test_daemon_release_depends_on_actual_work_and_the_registry_join(self):
        for wait, producer in (("daemon-admission", "connection-check"),
                               ("daemon-admission", "daemon-registry"), ("daemon-registry", "drain"),
                               ("daemon-shutdown", "daemon-admission"), ("daemon-shutdown", "daemon-registry")):
            with self.subTest(wait=wait, producer=producer):
                catalog = wait_contracts.read()
                catalog["waits"][wait]["producers"].remove(producer)
                with self.assertRaisesRegex(ValueError, producer):
                    wait_contracts.verify(catalog)

    def test_daemon_owner_edits_require_review_of_their_real_compilation_units(self):
        catalog = wait_contracts.read()
        for owner in ("DaemonServer", "RequestLedger", "DaemonMailerRegistry", "DaemonShutdown"):
            self.assertIn(owner, catalog["sources"])
            catalog["sources"][owner] = "0" * 64
        with self.assertRaises(ValueError) as error:
            wait_contracts.verify(catalog)
        for owner in ("DaemonServer", "RequestLedger", "DaemonMailerRegistry", "DaemonShutdown"):
            self.assertRegex(str(error.exception), owner + " .* affects daemon-")

    def test_collapsing_two_model_steps_cannot_cover_both_waits(self):
        for early, late in (("diagnostic-own-lease", "diagnostic-busy-turn"),
                            ("probe-wait", "probe-admission-interrupt"),
                            ("probe-inline", "probe-rejected"),
                            ("probe-before-token", "probe-token-failure"),
                            ("probe-token-source", "probe-before-token"),
                            ("probe-token-failure", "probe-before-connect"),
                            ("probe-invalid-continue", "probe-invalid-interrupted"),
                            ("probe-local-continue", "probe-capture"),
                            ("probe-capture", "probe-address"),
                            ("probe-capture", "probe-session"),
                            ("probe-close-member", "probe-close-stage"),
                            ("probe-close-stage", "probe-close-initiator"),
                            ("probe-address", "probe-prepared"),
                            ("probe-prepared", "probe-support"),
                            ("probe-setup-continue", "probe-setup-interrupted"),
                            ("probe-return", "probe-finish"),
                            ("probe-visit-peer", "probe-stop-peer"),
                            ("probe-admission-retired", "probe-admitted-retirement")):
            with self.subTest(case=late):
                registry = cases()
                registry[late] = replace(registry[late], inputs=registry[early].inputs)
                with self.assertRaisesRegex(ValueError, late):
                    wait_contracts.verify_handoffs(wait_contracts.read()["waits"], registry)

    def test_a_new_intermediate_step_needs_its_own_interruption_schedule(self):
        registry = cases()
        normal = registry["probe-normal"]
        actions = {**normal.profile.actions, "admit": ("", [("AnotherWait", None), ("Enter", None)])}
        registry[normal.id] = replace(normal, profile=replace(normal.profile, actions=actions))
        with self.assertRaisesRegex(ValueError, "AnotherWait"):
            wait_contracts.verify_handoffs(wait_contracts.read()["waits"], registry)

    def test_a_listener_wait_cannot_reuse_the_schedule_from_another_wait(self):
        registry = cases()
        alarm = registry["publication-install-pause"]
        registry[alarm.id] = replace(alarm, inputs=registry["publication-fifo-pause"].inputs)
        with self.assertRaisesRegex(ValueError, alarm.id):
            wait_contracts.verify_handoffs(wait_contracts.read()["waits"], registry)

    def test_route_capture_depends_on_publication_and_the_check_must_revalidate_after_waiting(self):
        for field, required in (("producers", "pool-publication"), ("java", "DeliveryRouteInspectionTest")):
            with self.subTest(field=field):
                catalog = wait_contracts.read()
                self.assertIn(required, catalog["waits"]["connection-check"][field])
                catalog["waits"]["connection-check"][field].remove(required)
                with self.assertRaisesRegex(ValueError, "connection-check"):
                    wait_contracts.verify(catalog)

    def test_graph_identifies_the_producer_that_can_complete_each_wait(self):
        catalog = wait_contracts.read()
        wait_contracts.verify(catalog)
        graph = wait_contracts.graph(catalog)
        self.assertIn('"listener-offer" -> "listener-refresh"', graph)
        self.assertIn('"listener-refresh" -> "lease-pickup"', graph)
        self.assertIn('"listener-offer" -> "turn"', graph)
        self.assertIn('"observer" -> "drain"', graph)
        self.assertIn('"drain" -> "turn"', graph)
        self.assertIn('"drain" -> "connection-check"', graph)
        self.assertIn('"drain" -> "session-snapshot"', graph)
        self.assertIn('"connection-check" -> "session-snapshot"', graph)
        self.assertIn('"daemon-admission" -> "connection-check"', graph)
        self.assertIn('"turn" -> "connection-check"', graph)
        self.assertIn('"connection-check" -> "pool-publication"', graph)
        self.assertNotIn('"connection-check" -> "connection-check"', graph)
        self.assertNotIn('"connection-check" -> "turn"', graph)
        self.assertIn('"turn" -> "observer"', graph)
        self.assertIn('"turn" -> "pool-room"', graph)
        self.assertIn('"pool-room" -> "retained-lease"', graph)
        self.assertNotIn('"retained-lease" -> "connection-check"', graph)
        self.assertIn('"retained-lease" -> "rate-turn"', graph)
        self.assertIn('"rate-turn" -> "rate-reentry"', graph)
        self.assertNotIn('"rate-reentry" -> "pool-room"', graph)
        self.assertNotIn('"rate-turn" -> "pool-room"', graph)
        self.assertIn('"drain" -> "retry"', graph)
        self.assertIn('"retry" -> "turn"', graph)
        self.assertIn('"retry" -> "timer"', graph)
        self.assertIn('"handoff" -> "turn"', graph)
        self.assertIn('"termination" -> "turn"', graph)
        self.assertIn('"drain" -> "pool-retirement"', graph)
        self.assertIn('"batch-drain" -> "pool-retirement"', graph)
        self.assertIn('"pool-retirement" -> "pool-callback"', graph)
        self.assertIn('"turn" -> "pool-callback"', graph)
        self.assertIn('"turn" -> "lease-pickup"', graph)
        self.assertIn('"pool-retirement" -> "pool-publication"', graph)
        self.assertIn('"pool-retirement" -> "lease-pickup"', graph)

    def test_disappearing_waits_and_calls_masquerading_as_declarations_fail_review(self):
        catalog = wait_contracts.read()
        catalog["waits"]["rate-turn"]["producers"].remove("rate-reentry")
        with self.assertRaisesRegex(ValueError, "rate-reentry"):
            wait_contracts.verify(catalog)
        catalog = wait_contracts.read()
        catalog["waits"]["retry"]["producers"].remove("timer")
        with self.assertRaisesRegex(ValueError, "timer"):
            wait_contracts.verify(catalog)
        del catalog["waits"]["timer"]
        with self.assertRaisesRegex(ValueError, "timer"):
            wait_contracts.verify(catalog)
        catalog = wait_contracts.read()
        catalog["waits"]["observer"]["sources"].append("MailerImpl.beginEmail")
        with self.assertRaisesRegex(ValueError, "MailerImpl.beginEmail"):
            wait_contracts.verify(catalog)

    def test_mixed_listeners_require_both_offer_and_route_evidence(self):
        for wait, suite in (("listener-offer", "MixedListenerProgressTest"),
                            ("listener-refresh", "PublishedPoolRoomTest"),
                            ("listener-offer", "MixedListenerReplayTest")):
            catalog = wait_contracts.read()
            catalog["waits"][wait]["java"].remove(suite)
            with self.assertRaisesRegex(ValueError, wait):
                wait_contracts.verify(catalog)

    def test_rate_wait_coverage_includes_reporting_and_telemetry(self):
        for suite in ("PoolRateTimingTest", "MailSendTelemetryDiagnosticsTest"):
            catalog = wait_contracts.read()
            catalog["waits"]["rate-reentry"]["java"].remove(suite)
            with self.assertRaisesRegex(ValueError, "rate-reentry"):
                wait_contracts.verify(catalog)

    def test_provider_dispatch_and_disposal_are_part_of_the_lease_contract(self):
        for suite in ("FailoverProviderContractTest", "RetryProviderBoundaryContractTest",
                      "MailTransportAdapterResolverTest"):
            catalog = wait_contracts.read()
            self.assertIn(suite, catalog["waits"]["lease-pickup"]["java"])
            catalog["waits"]["lease-pickup"]["java"].remove(suite)
            with self.assertRaisesRegex(ValueError, "lease-pickup"):
                wait_contracts.verify(catalog)

    def test_batch_and_progress_boundaries_are_part_of_the_inventory(self):
        catalog = wait_contracts.read()
        del catalog["waits"]["batch-drain"]["java"]
        with self.assertRaisesRegex(ValueError, "batch-drain"):
            wait_contracts.verify(catalog)
        catalog = wait_contracts.read()
        catalog["sources"]["BatchTransportExecutor"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "BatchTransportExecutor.*batch-drain"):
            wait_contracts.verify(catalog)
        catalog = wait_contracts.read()
        catalog["sources"]["MailSendProgressDispatcher"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "MailSendProgressDispatcher.*progress-dispatch"):
            wait_contracts.verify(catalog)

    def test_boundary_report_requires_the_current_run_to_have_passing_cases(self):
        suite = "BatchTransportExecutorShutdownTest"
        identity = qualified_class(suite)
        prefix = f'<testsuite name="{identity}"><properties><property name="execution.replayRun" value="new"/></properties>'
        def report(cases):
            return ET.fromstring(prefix + cases + "</testsuite>")

        passing = report("".join(f'<testcase classname="{identity}" name="{name}"/>' for name in sorted(required_cases(suite))))
        wait_contracts.verify_boundary_report(suite, passing, "new")
        with self.assertRaisesRegex(ValueError, "stale report"):
            wait_contracts.verify_boundary_report(suite, passing, "old")
        for cases in ("", f'<testcase classname="{identity}" name="unrelated"><skipped/></testcase>',
                      f'<testcase classname="{identity}" name="unrelated"><failure/></testcase>'):
            with self.subTest(cases=cases), self.assertRaisesRegex(ValueError, "incomplete coverage"):
                wait_contracts.verify_boundary_report(suite, report(cases), "new")

    def test_activation_cannot_register_a_pool_before_the_whole_route_is_prepared(self):
        for method, first, second in (
                ("MailerImpl.construct", "constructNode", "MailerImpl$ConstructionAttempt.activatePools"),
                ("MailerImpl$ConstructionAttempt.rollback", "MailerImpl$ConstructionAllowance.retireResources",
                 "SessionConfigurationChanges$Applied.restore"),
                ("MailerImpl$ConstructionAttempt.rollback", "SessionConfigurationChanges$Applied.restore",
                 "MailerImpl.releaseSessionOwnership")):
            decisions = {key: value.split() for key, value in handoff_checks.DECISIONS.items()}
            operations = decisions[method]
            a, b = operations.index(first), operations.index(second)
            self.assertLess(a, b)
            operations[a], operations[b] = operations[b], operations[a]
            with self.assertRaisesRegex(ValueError, "Review waits"):
                handoff_checks.check_decisions(decisions)

    def test_permissions_cannot_reuse_an_old_marker_or_exchange_callbacks(self):
        suite = "CoreDemandTest"
        identity = qualified_class(suite)
        report = ET.fromstring(f'<testsuite name="{identity}"><properties>'
                               '<property name="execution.replayRun" value="new"/></properties></testsuite>')
        for index, name in enumerate(("core-demand-close", "core-demand-final"), 1):
            test = ET.SubElement(report, "testcase", classname=identity, name=f"replay(ExecutionScenario)[{index}]")
            ET.SubElement(test, "system-out").text = "SJM-REPLAY " + name
        wait_contracts.verify_boundary_report(suite, report, "new")
        with self.assertRaisesRegex(ValueError, "stale report"):
            wait_contracts.verify_boundary_report(suite, report, "different")
        first, last = report.findall("testcase/system-out")
        first.text, last.text = last.text, first.text
        with self.assertRaisesRegex(ValueError, "marker"):
            wait_contracts.verify_boundary_report(suite, report, "new")
        first.text, last.text = last.text, first.text
        ET.SubElement(report.findall("testcase")[0], "skipped")
        with self.assertRaisesRegex(ValueError, "incomplete coverage"):
            wait_contracts.verify_boundary_report(suite, report, "new")

    def test_passing_other_diagnostics_cannot_replace_the_handoff_regressions(self):
        # Distinct named tests for the two call shapes prevent a repeated boolean parameter
        # from appearing to prove both. Older paired cases still require both invocations.
        paired = {
            "DeliveryRouteInspectionTest": [
                "interruptedDuringSessionAccessSkipsCredentials(boolean)",
                "interruptedDuringTokenRequestSkipsTheNextRelay(boolean)",
                "executorFailureOnlyWinsBeforePickup(boolean)",
                "anEarlierQuitRefusalSurvivesInterruptionAtDestinationReturn(boolean)",
                "intermediateRetirementAfterAdmissionLetsTheLastRelayFinish(boolean)"],
            "SmtpConnectionProbeTest": [
                "interruptAfterOneAnswerStopsTheNextCheckAndPreservesEarlierEvidence(int)",
                "connectionCheckInterruptedDuringQuitKeepsFindingsWithoutSuccess(boolean)",
                "interruptionWhileReturningTheScopeCannotBeHiddenBySuccessfulCleanup(boolean)",
                "interruptDuringCleanupRetainsTheReplyAndPreventsSuccess(String)"],
        }
        examples = {suite: {f"{method}[{index}]" for method in methods for index in (1, 2)}
                    for suite, methods in paired.items()}
        examples["ExecutionScenarioTest"] = {"retirementCannotChangeOwnerOrMoveAcrossTheRecipientReply"}
        examples["ServerKeyRotationTest"] = {"backgroundWarmupChecksTheRelayKeyBeforeLogin",
                                             "retryRejectsANewUnapprovedKeyAndRetainsTheRefusalReceipt",
                                             "drainingOwnersKeepTheirPinsAndTheNextOwnerRechecksTheSameHost"}
        examples["CliSelectedMailerProfileTest"] = {"aChangedKeyCannotBorrowAnAuthenticatedConnection"}
        examples["DaemonStartupConfigurationProcessTest"] = {
            f"aBlankPinCannotDisappearDuringDaemonStartup(String)[{i}]" for i in range(1, 5)}
        examples["SessionApplicationContractTest"] = {
            "parentStartupFailureDrainsThePrivateChildBeforeReleasingTheSession",
            "checkedPoolExitAndCheckedRestorationFailureKeepOwnershipProtected",
            "finalProviderLookupRestoresTheSuppliedSessionOnFailure(String)[1]",
            "onlyAValidatedPrivateRouteCanWarmUp(String)[2]"}
        examples["SmtpPublicKeyPinningTest"] = {"allRoutesKeepTheirOwnPinEvidenceWhenCheckingRecipients",
                                                "stockAngusChecksTheKeyOnAnActualPipeliningEngine(boolean)[2]"}
        examples["MailerPickupContractTest"] = {"rejectionAfterPickupBeforeTokenLookupCannotReplaceTheWorker"}
        examples["ServerKeyRotationTest"].update({
            "verifyTheNegotiatedLeafAcrossRotation(String)[3]",
            "approvingTheKeyDoesNotGrantTrustOrPermitTheWrongHost(boolean)[2]"})
        examples["SmtpPublicKeyPinningTest"].update({
            "trustedRelayWithAnUnapprovedKeyStopsBeforeLogin(TransportStrategy)[1]",
            "clusterMembersAtOneHostEachUseTheirOwnLockedKeys",
            "bothProbesRejectALostTlsRestrictionBeforeOpeningAnotherConnection(boolean, String, String)[12]",
            "unsupportedProtocolProviderPairStaysOffline(String)[2]",
            "copiedEndpointUsesMailWideHostAndNumericPortValue(boolean)[2]"})
        examples["SessionApplicationContractTest"].update({
            "onlyAValidatedPrivateRouteCanWarmUp(String)[6]", "captureAllRegistrationInputsBeforeStartingAnyPool(String)[5]"})
        examples["SessionConstructionContractTest"] = {"injectedConfigurationFailureReleasesOnlyTheOwnedExecutor(boolean, String)[10]"}
        examples["ServerPublicKeyPinConfigurationTest"] = {
            "theNamedTlsConflictIdentifiesItsWinningDeclaration(String, String)[5]",
            "onlyTheTransportOwnerCanRequireAnUpgrade(String)[2]", "theProbeMustOwnItsCopyAndKeepTheSelectedProvider(String)[3]"}
        examples["CliTlsConfigurationTest"] = {"pinSyntaxCannotDisappearIntoOptionalCredentials(String, Path)[3]"}
        examples["ProbeSettingsDecorationTest"] = {
            f"theLastProviderWriteCannotChangeTheDestination(String, String, boolean)[{index}]" for index in range(1, 7)}
        examples["ProbeSessionTest"] = {
            f"aProviderClassSelectorCannotRedirectEitherProbe(String, String)[{index}]" for index in range(1, 5)}
        examples["ProbeSessionTest"].add("aStoreCannotServeAsAProbeTransport")
        for suite, expected in examples.items():
            identity = qualified_class(suite)
            if suite == "DeliveryRouteInspectionTest":
                expected.update(f"bothClosingScopesDrainAtTheirOwnReturn(boolean, ReturnStop)[{index}]" for index in range(1, 7))
                for method in ("interruptionWhileWaitingForTheNextRelayPreservesTheFirstReportAndSkipsLogin",
                               "interruptionDuringAdmissionSkipsLogin", "retirementDuringAdmissionSkipsLogin",
                               "retirementWhileWaitingSkipsCredentialsAndKeepsEarlierFindings",
                               "interruptDuringInitiatorReleasePreservesSuccessfulRoutes"):
                    expected.update((method + "ForConnection", method + "ForRecipients"))
            self.assertTrue(expected.issubset(required_cases(suite)))
            for missing in expected:
                with self.subTest(suite=suite, removed=missing):
                    report = ET.fromstring(f'<testsuite name="{identity}"><properties><property name="execution.replayRun" value="new"/>'
                                           f'</properties><testcase classname="{identity}" name="unrelated"/></testsuite>')
                    for name in required_cases(suite) - {missing}:
                        ET.SubElement(report, "testcase", classname=identity, name=name)
                    with self.assertRaisesRegex(ValueError, "handoff"):
                        wait_contracts.verify_boundary_report(suite, report, "new")
                    ET.SubElement(report, "testcase", classname=identity, name=missing)
                    wait_contracts.verify_boundary_report(suite, report, "new")

    def test_unknown_producer_unreviewed_source_and_missing_control_require_review(self):
        for field, change, reason in (
                ("producers", ["missing"], "missing"),
                ("sources", ["Unknown.close"], "Unknown"),
                ("evidence", ["close-missing"], "close-missing")):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, reason):
                catalog = wait_contracts.read()
                catalog["waits"]["observer"][field] = change
                wait_contracts.verify(catalog)

        catalog = wait_contracts.read()
        catalog["sources"]["MailerImpl"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "MailerImpl.*observer"):
            wait_contracts.verify(catalog)

    def test_resolved_dependency_changes_require_review(self):
        catalog = wait_contracts.read()
        jars = [name + "-" + version + ".jar" for name, version in catalog["dependencies"].items()]
        wait_contracts.verify_dependencies(catalog, jars)
        for changed in (jars[1:], jars + [jars[0]], jars + ["smtp-connection-pool-0.0.0.jar"]):
            with self.subTest(changed=changed), self.assertRaisesRegex(ValueError, "dependency"):
                wait_contracts.verify_dependencies(catalog, changed)
