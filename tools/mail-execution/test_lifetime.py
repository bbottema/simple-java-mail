"""Check the first wrong effect and the legal alternatives that use the same participants."""
import tempfile
import unittest
from pathlib import Path

import check
from scenarios import cases
from tlc_profiles import parse_profiles


class LifetimeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jar = check.checker(None)
        work = tempfile.TemporaryDirectory()
        cls.addClassCleanup(work.cleanup)
        cls.reports = Path(work.name)

    def trace(self, model, case):
        return check.check(self.jar, model, case, self.reports)

    def test_waiting_workers_cannot_advance_even_though_unrelated_work_continues(self):
        for case, modes, needed in (("Retained", {"retained"}, "done"),
                                    ("Direct", {"queue", "chain", "transfer"}, "queued"),
                                    ("Retry", {"retry"}, "parked")):
            with self.subTest(case=case):
                trace = self.trace("WorkerWaitGraph", case)
                self.assertEqual("cycle", trace.loop["kind"])
                self.assertEqual("Other", trace.loop["action"])
                last = trace.states[-1]
                self.assertIn(last["mode"], modes)
                self.assertEqual(needed, last["jobs"][0])
                self.assertEqual({"waiting"}, set(last["call"]))
                self.assertEqual(len(last["call"]), len(last["entries"]))

    def test_three_callers_can_form_a_ring_or_exhaust_the_workers_needed_by_a_queue(self):
        for case, mode, job in (("RingReach", "longCycle", "done"), ("ChainReach", "chain", "queued")):
            with self.subTest(case=case):
                trace = self.trace("WorkerWaitGraph", case)
                self.assertEqual("Ask 3", trace.actions[-1])
                self.assertEqual([1, 2], trace.states[-2]["entries"])
                last = trace.states[-1]
                self.assertEqual((mode, job), (last["mode"], last["jobs"][0]))
                self.assertEqual(["waiting", "waiting", "refused"], last["call"])

    def test_interruption_removes_only_one_of_two_waits_from_the_same_borrower(self):
        both = self.trace("WorkerWaitGraph", "BranchesReach").states[-1]
        self.assertEqual(["waiting", "waiting", "refused", "refused"], both["call"])
        self.assertEqual([1, 2], both["entries"])
        split = self.trace("WorkerWaitGraph", "InterruptReach")
        interruption = split.actions.index("Interrupt 1")
        self.assertEqual([1, 2], split.states[interruption]["entries"])
        self.assertEqual([2], split.states[interruption + 1]["entries"])
        self.assertLess(interruption, split.actions.index("Ask 3"))
        self.assertEqual(["interrupted", "waiting", "waiting", "refused"], split.states[-1]["call"])
        self.assertEqual([2, 3], split.states[-1]["entries"])

    def test_a_wait_can_be_independent_or_share_an_already_counted_worker(self):
        for case, mode in (("PerCall", "nested"), ("Stale", "released")):
            trace = self.trace("WorkerWaitGraph", case)
            self.assertEqual(mode, trace.states[-1]["mode"])
            self.assertIn("refused", trace.states[-1]["call"])
        nested = self.trace("WorkerWaitGraph", "NestedReach")
        self.assertEqual(["waiting", "waiting"], nested.states[-1]["call"])
        moved = self.trace("WorkerWaitGraph", "TransferReach")
        self.assertLess(moved.actions.index("Ask 1"), moved.actions.index("Transfer"))
        self.assertLess(moved.actions.index("Transfer"), moved.actions.index("Ask 2"))
        self.assertEqual("independent", moved.states[-1]["jobs"][0])

    def test_late_escalation_joins_after_drain_and_early_escalation_keeps_cleanup_waiting(self):
        bad = self.trace("BatchCleanupLaunch", "LateForce")
        self.assertEqual("Escalate", bad.actions[-1])
        self.assertEqual("retiring", bad.states[-2]["phase"])
        self.assertEqual("claimed", bad.states[-1]["force"])
        early = self.trace("BatchCleanupLaunch", "EarlyReach")
        self.assertTrue(early.actions[-1].startswith("ReturnOperation "))
        self.assertLess(early.actions.index("Escalate"), len(early.actions) - 1)
        early = early.states[-1]
        self.assertEqual(("running", [False, False], "claimed"), (early["phase"], early["active"], early["force"]))
        held = self.trace("BatchCleanupLaunch", "LeasesReach")
        self.assertEqual("ReturnForce", held.actions[-1])
        self.assertEqual(["held", "held"], held.states[-2]["leases"])
        self.assertEqual([True, True], held.states[-1]["active"])
        self.assertEqual(["invalid", "invalid"], held.states[-1]["leases"])
        late = self.trace("BatchCleanupLaunch", "LateReach")
        self.assertLess(late.actions.index("BeginRetirement"), late.actions.index("Escalate"))
        self.assertEqual("joined", late.states[-1]["force"])

    def test_returning_either_callback_leaves_the_other_accepted_across_force(self):
        for i in (1, 2):
            remaining = [False, True] if i == 1 else [True, False]
            with self.subTest(first=i):
                after = self.trace("BatchCleanupLaunch", f"AfterForce{i}Reach")
                self.assertEqual(f"ReturnOperation {i}", after.actions[-1])
                self.assertEqual("returned", after.states[-2]["force"])
                self.assertEqual([True, True], after.states[-2]["active"])
                self.assertEqual(remaining, after.states[-1]["active"])
                self.assertEqual(["invalid", "invalid"], after.states[-1]["leases"])

                before = self.trace("BatchCleanupLaunch", f"BeforeForce{i}Reach")
                self.assertEqual("ReturnForce", before.actions[-1])
                self.assertIn(f"ReturnOperation {i}", before.actions[:-1])
                self.assertEqual(remaining, before.states[-2]["active"])
                self.assertEqual(remaining, before.states[-1]["active"])
                self.assertEqual(["held" if live else "released" for live in remaining], before.states[-2]["leases"])
                self.assertEqual(["invalid" if live else "released" for live in remaining], before.states[-1]["leases"])

    def test_retry_finishes_before_the_first_launch_failure_is_reported(self):
        bad = self.trace("MailerShutdown", "Overwrite")
        self.assertEqual("Finish", bad.actions[-1])
        self.assertEqual("reporting", bad.states[-2]["first"])
        self.assertEqual(bad.states[-1]["phase"], bad.states[-1]["first"])
        launch = self.trace("MailerShutdown", "LaunchReach")
        self.assertEqual("Reenter join", launch.actions[-1])
        self.assertEqual("starting", launch.states[-2]["phase"])
        self.assertEqual("view", launch.states[-1]["hook"])

    def test_first_claim_distinguishes_cleanup_from_a_failed_marker_repair(self):
        good = self.trace("SessionClaim", "FirstReach")
        self.assertEqual("CheckOwner", good.actions[-1])
        self.assertEqual("clean", good.states[-2]["phase"])
        self.assertEqual("built", good.states[-1]["probe"])
        lost = self.trace("SessionClaim", "Rollback")
        self.assertEqual("restoring", lost.states[lost.actions.index("Remove")]["phase"])
        self.assertEqual("absent", lost.states[-1]["token"])
        self.assertFalse(lost.states[-1]["retained"])
        for case, prior in (("CloseReach", "running"), ("RollbackReach", "restoring")):
            with self.subTest(case=case):
                trace = self.trace("SessionClaim", case)
                self.assertEqual(prior, trace.states[trace.actions.index("Remove")]["phase"])
                self.assertEqual(["Restore", "CheckOwner"], trace.actions[-2:])
                last = trace.states[-1]
                self.assertEqual(("absent", True, "refused"), (last["token"], last["retained"], last["probe"]))

    def test_a_failed_reporter_cannot_lose_or_replay_the_withdrawn_work(self):
        for case, step in (("Rejected", "Reject"), ("Discard", "Fail"), ("Skip", "Fail"),
                           ("Inline", "Take"), ("Revive", "Late")):
            with self.subTest(case=case):
                trace = self.trace("ReporterHandoff", case)
                self.assertEqual(step, trace.actions[-1].split()[0])
                self.assertEqual([], trace.states[-2]["picked"])
                if case == "Revive":
                    self.assertIn("Fail", trace.actions)
                    self.assertIn("submitted", trace.states[-1]["wrapper"])
        retry = self.trace("ReporterHandoff", "RetryReach")
        self.assertEqual(["Place 1", "Launch 1", "Fail", "Launch 1", "Start", "Take", "Notify", "Complete", "Retire"],
                         retry.actions)
        self.assertEqual([1], retry.states[3]["queue"])
        self.assertEqual([1], retry.states[-1]["completed"])

    def test_the_same_reporter_serves_a_concurrent_or_later_caller(self):
        extra = self.trace("ReporterHandoff", "Parallel")
        self.assertTrue(extra.states[-2]["live"])
        self.assertNotEqual(0, extra.states[-1]["starter"])
        busy = self.trace("ReporterHandoff", "BusyReach")
        self.assertEqual("Place 2", busy.actions[-1])
        self.assertEqual(([1], [], [2]), tuple(busy.states[-1][field] for field in ("seen", "completed", "queue")))
        for case in ("PeerReach", "CallerReach"):
            with self.subTest(case=case):
                trace = self.trace("ReporterHandoff", case)
                if case == "PeerReach":
                    self.assertEqual(["Launch 1", "Place 2", "Join 2", "Fail"], trace.actions[1:5])
                else:
                    self.assertEqual(2, trace.actions.count("Fail"))
                    self.assertLess(max(i for i, step in enumerate(trace.actions) if step == "Fail"),
                                    trace.actions.index("Place 2"))
                self.assertEqual(1, trace.actions.count("Start"))
                last = trace.states[-1]
                for field in ("picked", "seen", "completed"):
                    self.assertEqual([1, 2], last[field])
                self.assertEqual((2, "open"), (last["retired"], last["life"]))

    def test_shutdown_keeps_both_orders_of_the_start_request(self):
        for case in ("WaitingReach", "LaterReach"):
            with self.subTest(case=case):
                trace = self.trace("ReporterHandoff", case)
                self.assertEqual(2, trace.actions.count("Fail"))
                self.assertEqual(case == "WaitingReach", trace.actions[0] == "Shutdown")
                self.assertTrue(trace.states[trace.actions.index("Wake")]["wake"])
                count = 2 if case == "WaitingReach" else 1
                expected = ["Wake", "Assist"] + ["Take", "Notify", "Complete", "Retire"] * count + ["Drain"]
                self.assertEqual(expected, trace.actions[trace.actions.index("Wake"):])
                self.assertEqual(list(range(1, count + 1)), trace.states[-1]["completed"])
        armed = self.trace("ReporterHandoff", "RearmReach")
        self.assertEqual("Assist", armed.actions[-1])
        self.assertFalse(armed.states[-1]["wake"])
        lost = self.trace("ReporterHandoff", "Wake")
        self.assertEqual(["Assist", "Fail", "Reset"], lost.actions[-3:])
        self.assertTrue(lost.states[-2]["wake"])
        self.assertFalse(lost.states[-1]["wake"])

    def test_only_the_original_cancellation_can_complete_before_drain(self):
        for case, wrong in (("Twice", [1, 1]), ("Replace", [0])):
            with self.subTest(case=case):
                trace = self.trace("ReporterHandoff", case)
                self.assertEqual(1, trace.actions.count("Fail"))
                self.assertEqual("Complete", trace.actions[-1])
                self.assertEqual([1], trace.states[-1]["seen"])
                self.assertEqual(wrong, trace.states[-1]["completed"])
        early = self.trace("ReporterHandoff", "Early")
        self.assertEqual("Drain", early.actions[-1])
        self.assertEqual(([1], [], 0), tuple(early.states[-1][field] for field in ("seen", "completed", "retired")))

    def test_setup_close_waits_on_the_actual_reader_without_the_current_operation(self):
        stuck = self.trace("OperationEntry", "Unmarked")
        reader = stuck.states[-2]
        self.assertEqual(["Get", "CloseSelf"], stuck.actions[-2:])
        self.assertEqual(("direct", True, False, "open"),
                         (reader["path"], reader["held"], reader["current"], reader["life"]))
        self.assertEqual(("waiting", "draining"), (stuck.states[-1]["reply"], stuck.states[-1]["life"]))
        early = self.trace("OperationEntry", "Early")
        self.assertEqual("Retire", early.actions[-1])
        self.assertTrue(early.states[-1]["held"])
        denied = self.trace("OperationEntry", "Deny")
        self.assertEqual(("bound", "open"), (denied.states[-2]["phase"], denied.states[-2]["life"]))
        self.assertEqual("denied", denied.states[-1]["phase"])

    def test_admitted_settings_readers_keep_their_own_scope_through_shutdown(self):
        for case, path, use in (("DirectReach", "direct", "ready"), ("ChosenReach", "chosen", "prepare"),
                                ("SkippedReach", "skipped", "record")):
            with self.subTest(case=case):
                trace = self.trace("OperationEntry", case)
                self.assertEqual(["Get", "CloseSelf", "Seal", "Proceed"], trace.actions[-4:])
                reader = trace.states[-4]
                self.assertEqual((path, True, True, "original"),
                                 (reader["path"], reader["held"], reader["current"], reader["observed"]))
                last = trace.states[-1]
                self.assertEqual((use, True, True, "draining", "refused"),
                                 (last["use"], last["held"], last["current"], last["life"], last["reply"]))

    def test_failed_setup_returns_its_scope_when_shutdown_precedes_entry(self):
        trace = self.trace("OperationEntry", "FailureReach")
        self.assertEqual("direct", trace.states[0]["path"])
        self.assertTrue(trace.states[0]["throws"])
        self.assertEqual(["Seal", "Enter", "Get", "CloseSelf", "Proceed", "Release", "Publish"], trace.actions)
        leaving, released, final = trace.states[-3:]
        self.assertTrue(leaving["held"] and leaving["current"])
        self.assertEqual(("error", "pending", False, False),
                         (released["use"], released["result"], released["held"], released["current"]))
        self.assertEqual("error", final["result"])

    def test_an_old_registration_cannot_read_the_replacement_or_invent_a_skip(self):
        for case, path in (("ReadChosen", "chosen"), ("ReadSkipped", "skipped")):
            with self.subTest(case=case):
                trace = self.trace("OperationEntry", case)
                self.assertEqual(["Seal", "Retire", "Reuse", "Peek"], trace.actions)
                last = trace.states[-1]
                self.assertEqual((path, False, False, "replacement"),
                                 (last["path"], last["held"], last["current"], last["observed"]))
        rejected = self.trace("OperationEntry", "ReplacedReach")
        self.assertEqual(["Reuse", "Claim"], rejected.actions[-2:])
        self.assertEqual("none", rejected.states[-1]["observed"])
        for case, prior, result in (("PriorReach", True, "fallback"), ("AbsentReach", False, "capacity")):
            with self.subTest(case=case):
                trace = self.trace("OperationEntry", case)
                self.assertEqual(prior, trace.states[0]["prior"])
                last = trace.states[-1]
                self.assertEqual(("skipped", prior, "none", "none", result),
                                 (last["path"], last["prior"], last["observed"], last["use"], last["result"]))

    def test_publication_conflicts_use_the_real_owner(self):
        alias = self.trace("SessionClaim", "Alias").states[-1]
        self.assertEqual(("alias", "built"), (alias["where"], alias["inner"]))
        removal = self.trace("SessionClaim", "Removing")
        self.assertEqual("removing", removal.states[-2]["phase"])
        self.assertEqual("built", removal.states[-1]["probe"])
        overlap = self.trace("SessionClaim", "Reentrant")
        self.assertIn("Restore", overlap.actions)
        self.assertEqual(["inner", "third"], overlap.states[-1]["active"])
        lost = self.trace("RegistryJoin", "Late").states[-1]
        self.assertEqual("throws", lost["where"])
        self.assertIn("outer", lost["pool"])
        self.assertNotIn("outer", lost["sticky"])
        independent = self.trace("RegistryJoin", "IndependentReach").states[-1]
        self.assertEqual("otherRegistry", independent["where"])
        self.assertEqual(independent["pool"], independent["sticky"])

    def test_a_competing_borrower_and_a_retiring_lease_still_have_owners(self):
        stolen = self.trace("ClaimSetup", "ReleaseOther")
        self.assertEqual("Reserve", stolen.actions[-1])
        self.assertTrue(stolen.states[-2]["full"])
        self.assertNotEqual("none", stolen.states[-2]["cause"])
        self.assertFalse(stolen.states[-1]["full"])
        lost = self.trace("PoolRetirement", "SkipDisposal")
        self.assertEqual("Invalidate", lost.actions[-1])
        self.assertEqual("retiring", lost.states[-2]["registration"])
        self.assertEqual("held", lost.states[-2]["lease"])
        self.assertEqual("none", lost.states[-1]["lease"])

    def test_finite_close_replays_keep_the_ordinary_safety_rules(self):
        progress = {"ExecutionDependencies": ("Independent", {"ObserverReturns", "EachSendFinishes", "CloseSettles"}),
                    "SharedClose": ("Siblings", {"Settles"})}
        profiles = parse_profiles({m: (check.ROOT / f"{m}-{case}.cfg").read_text(encoding="utf-8")
                                   for m, (case, _) in progress.items()})
        for case in cases().values():
            if case.model in profiles:
                with self.subTest(case=case.id):
                    enabled = profiles[case.model]
                    replay = case.profile.spec
                    self.assertLessEqual(enabled.invariants, set(replay.invariants.split()))
                    self.assertLessEqual(enabled.properties - progress[case.model][1], set(replay.properties.split()))

    def test_key_callback_can_start_shutdown_while_registration_waits(self):
        stuck = self.trace("RegistryJoin", "Inversion")
        self.assertEqual("stutter", stuck.loop["kind"])
        self.assertEqual("waiting", stuck.states[-1]["phase"])
        self.assertEqual("inKey", stuck.states[-1]["gate"])
        late = self.trace("RegistryJoin", "Stale")
        self.assertEqual("Register", late.actions[-1])
        self.assertEqual("sealed", late.states[-2]["gate"])
        self.assertEqual("publishing", late.states[-1]["phase"])
