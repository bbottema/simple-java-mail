"""The two waits must come from admission and remain identifiable when other work runs."""
import tempfile
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

import check
import wait_contracts
from execution_trace import Trace
from scenarios import cases, from_trace
from scenario_model import histories


class DependencyTest(unittest.TestCase):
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
    def test_graph_identifies_the_producer_that_can_complete_each_wait(self):
        catalog = wait_contracts.read()
        wait_contracts.verify(catalog)
        graph = wait_contracts.graph(catalog)
        self.assertIn('"listener-offer" -> "listener-refresh"', graph)
        self.assertIn('"listener-refresh" -> "lease-pickup"', graph)
        self.assertIn('"listener-offer" -> "turn"', graph)
        self.assertIn('"observer" -> "drain"', graph)
        self.assertIn('"drain" -> "turn"', graph)
        self.assertIn('"turn" -> "observer"', graph)
        self.assertIn('"turn" -> "pool-room"', graph)
        self.assertIn('"pool-room" -> "retained-lease"', graph)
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
        prefix = '<testsuite><properties><property name="execution.replayRun" value="new"/></properties>'
        def report(cases):
            return ET.fromstring(prefix + cases + "</testsuite>")

        suite = "BatchTransportExecutorShutdownTest"
        passing = report("<testcase/>")
        wait_contracts.verify_boundary_report(suite, passing, "new")
        with self.assertRaisesRegex(ValueError, "stale report"):
            wait_contracts.verify_boundary_report(suite, passing, "old")
        for cases in ("", "<testcase><skipped/></testcase>", "<testcase/><testcase><failure/></testcase>"):
            with self.subTest(cases=cases), self.assertRaisesRegex(ValueError, "incomplete coverage"):
                wait_contracts.verify_boundary_report(suite, report(cases), "new")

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
