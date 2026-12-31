"""The replay contract covers real scheduling choices across domains."""
import tempfile
import unittest
from dataclasses import replace
from itertools import permutations
from pathlib import Path

import check
from execution_trace import Trace, action, trigger
from scenario_model import histories
from scenarios import Case, Profile, Specification, cases, from_trace


class DomainTest(unittest.TestCase):
    def test_optional_details_and_alarm_retirement_cannot_change_the_result(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            for name, result in (("history-refuse-release", ["retry"]),
                                 ("terminal-cleanup", ["1/ACCEPTED/cleanup"]),
                                 ("stop-alarm-failed", ["held", "cancelled-451", "free"])):
                case = registry[name]
                trace = check.check(jar, *case.source.split("-"), Path(tmp))
                self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                self.assertEqual([result], histories(jar, case, Path(tmp)))
                with self.assertRaises(ValueError):
                    from_trace(case, Trace([], trace.actions[:-1], None))

    def test_a_return_on_either_side_of_a_busy_reply_keeps_the_opening(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            for name in ("listener-mixed-during", "listener-mixed-return"):
                case = registry[name]
                trace = check.check(jar, *case.source.split("-"), Path(tmp))
                self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                self.assertEqual([["Bulk", "both", "both", "Orders", "entered"]], histories(jar, case, Path(tmp)))
                with self.assertRaises(ValueError):
                    from_trace(case, Trace(trace.states, trace.actions[:-1], trace.loop))

    def test_return_between_visits_keeps_the_missed_turn(self):
        case = cases()["join-dispatch-opening"]
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            trace = check.check(jar, "DispatchAdmissionJoin", "Spend", Path(tmp))
            self.assertEqual(case.inputs, from_trace(case, trace).inputs)
            self.assertEqual([["Billing", "Billing", "free", "Orders"]], histories(jar, case, Path(tmp)))
            with self.assertRaises(ValueError):
                from_trace(case, Trace(trace.states, trace.actions[:-1], trace.loop))

    def test_failover_controls_produce_inputs_but_never_supply_the_expected_outcome(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            for name, variant, last in (
                    ("lease-provider-local", "last", "fresh"),
                    ("incident-auth-cert", "last", "blocked"),
                    ("incident-checking", "forget", "blocked"),
                    ("incident-failed", "recheck", "blocked"),
                    ("incident-late", "late", "blocked"),
                    ("incident-new", "carry", "skip"),
                    ("visit-two-failures", "perAttempt", "due"),
                    ("switch-cancel", "read", "cancelled/one/free")):
                with self.subTest(case=name):
                    case = registry[name]
                    trace = check.check(jar, *case.source.split("-"), Path(tmp))
                    self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                    with self.assertRaises(ValueError):
                        from_trace(case, Trace([], trace.actions[:-1], None))
                    self.assertEqual([last], [row[-1] for row in histories(jar, case, Path(tmp))])
                    self.assertEqual(check.EXPECTED[case.source], case.guarantee)
                    self.assertIn(case.guarantee, case.profile.spec.invariants.split())
                    bad = replace(case.profile, constants={**case.profile.constants, "Variant": variant})
                    if name in ("incident-auth-cert", "incident-checking", "incident-failed"):
                        # Losing a restriction fails before the caller asks to skip.
                        # Replay the same fault past that check to exercise the decision too.
                        with self.assertRaisesRegex(ValueError, r"Invariant KindsRetained is violated\."):
                            histories(jar, replace(case, profile=bad), Path(tmp))
                        rules = bad.spec.invariants.split()
                        rules.remove("KindsRetained")
                        bad = replace(bad, spec=replace(bad.spec, invariants=" ".join(rules)))
                    with self.assertRaisesRegex(ValueError, rf"Invariant {case.guarantee} is violated\."):
                        histories(jar, replace(case, profile=bad), Path(tmp))

    def test_a_wake_between_the_last_read_and_idle_requires_another_pass(self):
        case = cases()["inspection-during"]
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            trace = check.check(jar, "Inspection", "Lost", Path(tmp))
            self.assertEqual(case.inputs, from_trace(case, trace).inputs)
            self.assertEqual([["one", "one", "billing", "idle"]], histories(jar, case, Path(tmp)))
            with self.assertRaises(ValueError):
                from_trace(case, Trace([], trace.actions[:-1], None))
            faulty = replace(case.profile, constants={"Variant": "single"})
            with self.assertRaisesRegex(ValueError, "WakeStillOwned"):
                histories(jar, replace(case, profile=faulty), Path(tmp))

    def test_scenario_start_is_independent_of_starting_a_dispatch_callback(self):
        spec = Specification("Dispatch", ("Dispatch",), "Init", "v", "[Act]_v", "Bounded NoLateEntry", "NoLostWake")
        profile = Profile(spec, "current", {"callbacks": 2}, {"Limit": 2, "Variant": "current"},
                          "dispatch", "Test", ("Billing",), {"run": ("started", [
                              ("Schedule(1)", None), ("Start(1)", 'offers["Billing"][1]')
                          ])})
        case = Case("start-callback", "Dispatch-Parallel", "Bounded", profile, "entry", "run")
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual([["current"]], histories(check.checker(None), case, Path(tmp)))

    def test_shutdown_cannot_revoke_a_place_already_retired_by_expiry(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            for ending, reason in (("expiry-before-drain", "RESERVATION_EXPIRED"),
                                   ("expiry-delayed-alarm", "EXECUTOR_SHUT_DOWN")):
                case = registry[ending]
                rows = histories(check.checker(None), case, Path(tmp))
                self.assertEqual([reason], [row[case.checkpoints.index("transfer")] for row in rows])
            case = registry["expiry-before-drain"]
            erased = replace(case.profile, constants={**case.profile.constants, "Variant": "erase"})
            with self.assertRaisesRegex(ValueError, "ExpiryWins"):
                histories(check.checker(None), replace(case, profile=erased), Path(tmp))

    def test_resume_rechecks_resources_without_inventing_an_outbox_wake(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            for ending in ("reject", "fail-check", "empty", "overlap", "wake"):
                case = registry["callbacks-resume-" + ending]
                rows = histories(check.checker(None), case, Path(tmp))
                expected = "quiet" if ending in ("empty", "overlap") else "entered"
                self.assertEqual([expected], [row[-1] for row in rows], ending)
            case = registry["callbacks-resume-reject"]
            silent = replace(case.profile, constants={**case.profile.constants, "Variant": "silentResume"})
            with self.assertRaisesRegex(ValueError, "ResumeRechecks"):
                histories(check.checker(None), replace(case, profile=silent), Path(tmp))

    def test_pool_wake_before_expiry_is_distinct_from_a_pool_signal(self):
        actions = ["Answer room", "Wake", "Expire", "Answer room"]
        self.assertEqual(["inspect", "wake", "expire", "room", "release", "restart"],
                         trigger("PoolCheck-LostWake", Trace([], actions, None)))
        for index, invalid in ((1, "Signal"), (1, "Expire"), (2, "Wake"), (3, "Answer failed")):
            changed = actions.copy()
            changed[index] = invalid
            with self.assertRaises(ValueError):
                trigger("PoolCheck-LostWake", Trace([], changed, None))

    def test_each_checkpoint_belongs_to_the_action_that_observes_it(self):
        for case in cases().values():
            with self.subTest(case=case.id):
                self.assertIn(case.source.split("-")[1], check.CHECKS[case.model])
                self.assertTrue(case.source.startswith(case.model + "-"))
                for labels, steps in case.instructions():
                    self.assertEqual(len(labels.split()), sum(bool(projection) for _, projection in steps))

    def test_joint_controls_preserve_the_external_trigger(self):
        registry = cases()
        for name, actions in (
                ("retained-pool-race", "Start PeerFinishes Select Lose Keep CheckA CheckB Complete Complete"),
                ("join-retry-decline", "Submit Upload Refuse Park Fire Busy Block Return QueueRetry Crash Decline Detach"),
                ("join-selector-signal", "Lease Outage Listen Wait Retire Due Signal"),
                ("join-selector-withdrawal", "Lease Outage Listen Wait Retire Due Signal Inspect Select Bind "
                                             "Claim Compete WaitAgain Abandon"),
                ("join-batch-waiting", "Batch First ChooseNext Retain Read Enter Refuse Wait")):
            case = registry[name]
            with self.subTest(case=name):
                self.assertEqual(case.inputs, from_trace(case, Trace([], actions.split(), None)).inputs)
                self.assertEqual("none", case.profile.constants["Fault"])
                for changed in (actions.split()[:-1], list(reversed(actions.split()))):
                    with self.assertRaises(ValueError):
                        from_trace(case, Trace([], changed, None))

    def test_admitted_retry_owes_a_report_even_if_the_worker_never_started(self):
        case = cases()["join-retry-startup"]
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            self.assertEqual([["two", "charged", "pending/busy", "451/2", "two"]], histories(jar, case, Path(tmp)))
            early = replace(case.profile, constants={**case.profile.constants, "Fault": "startup"})
            with self.assertRaisesRegex(ValueError, "RetryPlace"):
                histories(jar, replace(case, profile=early), Path(tmp))

    def test_a_withdrawn_retry_still_consumes_one_of_two_permits(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            for name in ("early", "double"):
                case = registry["permits-" + name]
                self.assertEqual([["full", "full", "one", "full", "two"]], histories(jar, case, Path(tmp)))
                faulty = replace(case.profile, constants={**case.profile.constants, "Variant": name})
                with self.assertRaisesRegex(ValueError, "Balanced"):
                    histories(jar, replace(case, profile=faulty), Path(tmp))

    def test_history_failure_does_not_skip_attempt_cleanup(self):
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            check.check(jar, "AttemptCleanup", "Safety", Path(tmp))
            trace = check.check(jar, "AttemptCleanup", "Skip", Path(tmp))
            self.assertEqual(["Submit", "Receive 451", "Record True"], trace.actions)

    def test_queued_cancellation_and_worker_loss_can_both_win_the_refusal(self):
        race = cases()["join-retry-race"]
        with tempfile.TemporaryDirectory() as tmp:
            actual = histories(check.checker(None), race, Path(tmp))
        prefix = ["two", "full", "pending/busy"]
        self.assertEqual([[*prefix, "451/2", "two"], [*prefix, "cancelled-451/2", "two"]], actual)

    def test_joined_handoffs_require_both_owners_to_respond(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            for name, missing in (("join-retry-decline", "Detach"), ("join-selector-signal", "Due"),
                                  ("join-selector-withdrawal", "WaitAgain"),
                                  ("join-batch-waiting", "CloseDuring")):
                case = registry[name]
                steps = case.steps.copy()
                steps.remove((missing, None))
                with self.subTest(case=name), self.assertRaisesRegex(ValueError, "Deadlock|blocked"):
                    histories(check.checker(None), case, Path(tmp), steps=steps)

    def test_control_traces_reject_ambiguous_or_impossible_inputs(self):
        for model, name, key, value in [
            ("Routing", "Setup", "response", "Outage"),
            ("Routing", "Reply", "reply", "Unknown"),
            ("Dispatch", "FailCheck", "s", 2),
            ("Dispatch", "Reject", "s", 1),
        ]:
            with self.subTest(model=model, action=name):
                event = dict(name=name, location=dict(module=model), context={key: value}, parameters=[key])
                self.assertEqual(f"{name} {value}", action(event, model))
                for wrong in (True, "UnknownAction", 0):
                    with self.assertRaises(ValueError):
                        action(dict(event, context={key: wrong}), model)

    def test_domain_inventory_includes_each_handoff_and_the_original_replays(self):
        drivers = {case.profile.driver for case in cases().values()}
        for driver in ("listener", "fifo", "timer", "worker", "live-fifo", "spare", "inspection",
                       "pool-recheck", "callbacks", "execution", "route", "route-pair", "expiry",
                       "replacement", "publication", "watch", "retry-turn", "retry-guard", "retry-permits", "evidence",
                       "recovery", "retained", "batch-retry", "retry-worker", "selector-recovery",
                       "lease-health", "incident", "visit", "switch", "close", "shared-close", "pool-time", "retained-pool", "rate-pool"):
            self.assertIn(driver, drivers)

    def test_all_expiry_orderings_remain_distinct(self):
        expiry = [case for case in cases().values() if case.profile.driver == "pool-recheck"
                  and "expire" in case.inputs.split() and "room" in case.inputs.split()]
        events = ("wake", "signal", "expire")
        orders = [tuple(e for e in case.inputs.split() if e in events) for case in expiry]
        expected = [("expire",), *permutations(("wake", "expire")), *permutations(("signal", "expire")),
                    *permutations(events)]
        self.assertCountEqual(expected, orders)

    def test_callback_identity_survives_slot_renumbering_but_cannot_switch_at_entry(self):
        case = cases()["callbacks-old-first"]
        actions = ["Schedule 3", "Start 3", "Wake", "Schedule 1", "Start 1"]
        self.assertEqual(case.inputs, from_trace(case, Trace([], actions, None)).inputs)
        for index, value in ((1, "Start 2"), (2, "Opening"), (3, "Schedule 3"), (4, "Start 3")):
            changed = actions.copy()
            changed[index] = value
            with self.subTest(change=value), self.assertRaises(ValueError):
                from_trace(case, Trace([], changed, None))

    def test_a_witness_cannot_change_which_handoff_the_fixture_exercises(self):
        registry = cases()
        changes = {
            "fifo-withdraw-alone": ("CloseBilling", None),
            "spare-opening": ("ReturnSecond", "ReturnWorker"),
            "execution-removal": ("StopQueued", "PrematureWithdrawal"),
            "route-busy-before": ("ChangeRoom B", "ChangeRoom C"),
            "route-strict-inspect": ("ReplaceB", None),
        }
        with tempfile.TemporaryDirectory() as tmp:
            for name, (step, replacement) in changes.items():
                with self.subTest(case=name):
                    case = registry[name]
                    trace = check.check(check.checker(None), *case.source.split("-"), Path(tmp))
                    self.assertEqual(case.inputs, from_trace(case, trace).inputs)
                    index = trace.actions.index(step)
                    if replacement:
                        trace.actions[index] = replacement
                    else:
                        trace.actions.pop(index)
                    with self.assertRaises(ValueError):
                        from_trace(case, trace)

    def test_a_changed_external_setup_decision_needs_review(self):
        with tempfile.TemporaryDirectory() as tmp:
            trace = check.check(check.checker(None), "Routing", "Stale", Path(tmp))
        case = cases()["route-busy-before"]
        for before, after in (("Setup Outage", "Setup Auth"), ("ChangeRoom B", "JoinC")):
            altered = [after if step == before else step for step in trace.actions]
            with self.subTest(event=after), self.assertRaises(ValueError):
                from_trace(case, Trace(trace.states, altered, None))

        changed = trace.actions.copy()
        changed.remove("ChangeRoom B")
        changed.insert(changed.index("Setup Outage"), "ChangeRoom B")
        with self.assertRaises(ValueError):
            from_trace(case, Trace(trace.states, changed, None))

    def test_cancelled_retry_handoff_cannot_be_revived_by_either_executor_reply(self):
        retry = cases()["execution-retry-reported"]
        # The worker may start, or the executor may refuse the already retired
        # wrapper. Either response arrives after the cancellation was published.
        index = retry.steps.index(("ExecutorResponds(TRUE)", None))
        refusal = retry.steps.copy()
        refusal[index] = ("ExecutorResponds(FALSE)", None)
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            expected = [["pending/busy", "pending/busy", "cancelled-451/busy", "cancelled-451/free"]]
            self.assertEqual(expected, histories(jar, retry, Path(tmp)))
            self.assertEqual(expected, histories(jar, retry, Path(tmp), steps=refusal))
            # A timer that never fired cannot reach the retry handoff barrier.
            rejected_timer = retry.steps.copy()
            rejected_timer[retry.steps.index(("TimerResponds(TRUE)", None))] = ("TimerResponds(FALSE)", None)
            with self.assertRaisesRegex(ValueError, "Deadlock|blocked"):
                histories(jar, retry, Path(tmp), steps=rejected_timer)

    def test_receipt_belongs_to_the_last_invocation_of_this_send(self):
        registry = cases()
        with tempfile.TemporaryDirectory() as tmp:
            jar = check.checker(None)
            for name, result in (("foreign", "0/none/failure"), ("retry-foreign", "1/451/failure"),
                                 ("retry-throw", "2/none/failure"), ("retry-unknown", "2/UNKNOWN/failure"),
                                 ("accepted-close", "1/ACCEPTED/cleanup")):
                with self.subTest(case=name):
                    case = registry["provider-" + name]
                    table = histories(jar, case, Path(tmp))
                    self.assertEqual([result], [row[-1] for row in table])

    def test_selected_retry_schedules_still_check_the_stale_event_invariants(self):
        for name in ("retry-late-alarm", "retry-late-task"):
            case = cases()[name]
            self.assertIn(case.guarantee, case.profile.spec.invariants.split())
            # Replace only the named stale callback behavior. A later legal
            # terminal result cannot hide the earlier ownership violation.
            fault = "alarm" if name.endswith("alarm") else "task"
            profile = replace(case.profile, constants={**case.profile.constants, "Fault": fault})
            with tempfile.TemporaryDirectory() as tmp, self.assertRaisesRegex(ValueError, case.guarantee):
                histories(check.checker(None), replace(case, profile=profile), Path(tmp))

    def test_retired_inputs_cannot_substitute_a_different_owner(self):
        registry = cases()
        checks = (
            ("recovery-owner", ["Outage", "Due", "Claim a", "Claim a"]),
            ("retry-guard-rejected", ["Publish True", "EnterProvider", "ReplyWith Temporary", "ReleaseWith True True",
                                      "TimerResponds True", "CallRetryExecutor", "ReenterClose D"]),
            ("watch-retirement", ["Begin", "Answer", "Retire"]),
            ("expiry-old-alarm", ["RequestTimed", "HoldTimed", "Elapse", "DeliverAlarm", "ClaimSuccessor"]),
            ("retained-disposal-failure", ["Begin batch", "AcceptFirst", "Recover", "FailRelease",
                                           "SelectNext", "Finish", "ReleasePrior"]),
            ("replacement-declined", ["Occupy", "Enqueue 451", "LoseWorker exit", "Decline"]),
        )
        for name, actions in checks:
            with self.subTest(case=name), self.assertRaises(ValueError):
                from_trace(registry[name], Trace([], actions, None))

    def test_recovery_race_accepts_either_owner_but_never_both(self):
        race = cases()["recovery-race"]
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual([["cooling", "due", "a"], ["cooling", "due", "b"]],
                             histories(check.checker(None), race, Path(tmp)))

    def test_a_withdrawn_worker_cannot_take_a_successors_place(self):
        case = cases()["replacement-withdrawn"]
        # The successor takes the returned place before the delayed task runs.
        # Removing that acquisition must make the schedule impossible.
        steps = case.steps.copy()
        steps.remove(("ReserveAgain", None))
        with tempfile.TemporaryDirectory() as tmp, self.assertRaisesRegex(ValueError, "Deadlock|blocked"):
            histories(check.checker(None), case, Path(tmp), steps=steps)
