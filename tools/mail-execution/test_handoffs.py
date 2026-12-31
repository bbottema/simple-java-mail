"""Keep the executor acknowledgement distinct from result reporting."""
import tempfile
import unittest
from itertools import product
from pathlib import Path

import check
from scenario_model import histories
from scenarios import Case, Profile, Specification


STARTUP = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                        "TurnOwnership SingleDecision StopAndReceipt StartupOwnership StartupResult "
                        "ReservedThroughExit WorkerHeldThroughCompletion OneCleanupPerEntry",
                        "SubmissionSafety StaleReplyIsHarmless InitialReplyIsHarmless ExitOwnerStable ClaimStaysFinal "
                        "ReportRequired ReportRelease")
HEALTHY = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
FIRST_RETRY = [("Publish(TRUE)", None), ("EnterProvider", None), ('ReplyWith("Temporary")', None),
               ("ReleaseWith(TRUE,TRUE)", None), ("TimerResponds(TRUE)", None), ("CallRetryExecutor", None)]
CACHED_RETRY = FIRST_RETRY + [("TakeWrapper", None), ("StartWrapper", None), ("CacheTurn", None),
                              ("StarterLosesExit", None)]


class HandoffTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jar = check.checker(None)

    def project(self, name, spec, constants, steps):
        observations = sum(projection is not None for _, projection in steps)
        profile = Profile(spec, "correct", {}, constants, "model-only", "HandoffTest", (),
                          {"run": (" ".join(f"checkpoint{i}" for i in range(observations)), steps)})
        case = Case(name, "model-only", "handoff", profile, "acknowledgement ordering", "run")
        with tempfile.TemporaryDirectory() as tmp:
            return histories(self.jar, case, Path(tmp))

    def control(self, case):
        with tempfile.TemporaryDirectory() as tmp:
            return check.check(self.jar, "SendRetry", case, Path(tmp))

    def test_stolen_exit_changes_the_owner_without_changing_the_place_count(self):
        trace = self.control("TakeExitFault")
        before, after = trace.states[-2:]
        self.assertEqual("StealExitOwnership", trace.actions[-1])
        self.assertEqual("Cached", before["handoff"]["physical"])
        self.assertEqual("Starter", after["handoff"]["physical"])
        self.assertTrue(before["send"]["workerOwed"])
        self.assertEqual(before["send"]["turn"], before["send"]["place"])
        self.assertEqual(before["send"], after["send"])

    def test_reuse_of_a_stopped_retry_is_caught_at_claim(self):
        trace = self.control("StaleRetryPhysical")
        before, after = trace.states[-2:]
        self.assertEqual("ReuseStoppedRetry", trace.actions[-1])
        self.assertEqual("Cached", before["handoff"]["physical"])
        self.assertGreater(before["send"]["turn"], 1)
        self.assertEqual("Done", before["send"]["phase"])
        self.assertEqual("Stopped", before["send"]["result"])
        self.assertFalse(before["send"]["started"])
        self.assertTrue(after["send"]["started"])
        self.assertEqual(before["send"]["entries"], after["send"]["entries"])

    def test_lost_second_return_is_distinct_from_early_release_or_a_kept_ticket(self):
        trace = self.control("LostReturn")
        before, after = trace.states[-2:]
        self.assertEqual("LoseSecondReturn", trace.actions[-1])
        self.assertEqual("WorkerLeaving", before["handoff"]["physical"])
        self.assertTrue(before["send"]["workerOwed"])
        self.assertFalse(before["send"]["reportOwed"])
        send = after["send"]
        self.assertFalse(send["workerOwed"] or send["reportOwed"] or send["ticket"])
        self.assertGreater(send["turn"], 1)
        self.assertEqual(send["turn"], send["place"])

    def test_worker_cannot_erase_both_acknowledgements_at_once(self):
        trace = self.control("DropReport")
        before, after = trace.states[-2:]
        self.assertEqual("DropPendingReport", trace.actions[-1])
        self.assertEqual("WorkerLeaving", before["handoff"]["physical"])
        self.assertTrue(before["send"]["workerOwed"] and before["send"]["reportOwed"])
        self.assertFalse(after["send"]["workerOwed"] or after["send"]["reportOwed"])
        self.assertEqual("Reporting", after["send"]["phase"])
        self.assertEqual(0, after["send"]["place"])

    def test_missing_retry_report_is_caught_at_rejection_before_the_worker_returns(self):
        trace = self.control("MissingReport")
        before, after = trace.states[-2:]
        self.assertEqual("OmitRetryReport", trace.actions[-1])
        self.assertEqual("Cached", before["handoff"]["physical"])
        self.assertTrue(before["handoff"]["active"] and before["handoff"]["lostExit"])
        self.assertEqual("CallingExecutor", before["send"]["phase"])
        self.assertFalse(after["handoff"]["active"])
        send = after["send"]
        self.assertEqual("ResumeFailed", send["result"])
        self.assertEqual("Reporting", send["phase"])
        self.assertTrue(send["workerOwed"] and send["ticket"])
        self.assertFalse(send["started"] or send["reportOwed"])
        self.assertEqual(send["turn"], send["place"])

    def test_stalled_worker_is_distinct_from_losing_a_stopped_retry_exit(self):
        for case in ("NoWorkerFairness", "StrandedRetry"):
            with self.subTest(case=case):
                trace = self.control(case)
                self.assertEqual("stutter", trace.loop["kind"])
                end = trace.states[-1]
                physical, send = end["handoff"]["physical"], end["send"]
                self.assertTrue(send["workerOwed"])
                self.assertEqual(send["turn"], send["place"])
                if case == "StrandedRetry":
                    self.assertIn("StrandStoppedRetry", trace.actions)
                    self.assertEqual("Stranded", physical)
                    self.assertGreater(send["turn"], 1)
                    self.assertEqual("Stopped", send["result"])
                    self.assertEqual("Temporary", send["receipt"])
                else:
                    self.assertIn("StartWrapper", trace.actions)
                    self.assertNotIn("StrandStoppedRetry", trace.actions)
                    self.assertIn(physical, ("Started", "Cached", "Skip", "WorkerLeaving"))

    def test_rejection_can_finish_the_borrower_before_the_supplier_recovers_its_place(self):
        complete = r'IF send.owners = {} /\ send.workerOwed /\ send.place = 1 /\ ~send.reportOwed /\ shutdown = "Draining" THEN send.result ELSE "wrong-drain"'
        returned = r'IF send.place = 0 /\ ~send.workerOwed /\ send.entries = {} THEN "free" ELSE "leaked"'
        done = r'IF Finished /\ shutdown = "Closed" /\ send.decisions = 1 THEN send.result ELSE "unfinished"'
        for owner, start, retire in (
                ("worker", "TakeWrapper StartWrapper CacheTurn", "SkipStale SkipExit"),
                ("late-read", "TakeWrapper StartWrapper", "CacheTurn SkipExit"),
                ("peer", "RemoveByPeer PeerWinsExit", "RetirementCallback")):
            with self.subTest(owner=owner):
                actions = (start + " StarterLosesExit CallerWinsAfterLoss BeginShutdown TakeReport ReportResult").split()
                steps = [(step, None) for step in actions] + [("FinishCompletion", complete)]
                steps += [(step, None) for step in retire.split()]
                steps += [("PhysicalReturn", returned), ("FinishShutdown", done)]
                self.assertEqual([["Rejected", "free", "Rejected"]],
                                 self.project("lost-" + owner, STARTUP, HEALTHY, steps))

    def test_starter_can_take_exit_only_before_start(self):
        claimed = r'IF send.place = 1 /\ send.workerOwed /\ ~send.started THEN Physical ELSE "lost-place"'
        returned = r'IF send.place = 0 /\ ~send.workerOwed /\ handoff.initialPending THEN send.result ELSE "early"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {} THEN send.result ELSE "unfinished"'
        steps = [("TakeWrapper", None), ("StarterWinsExit", claimed), ("StartupReturn", returned),
                 ("Publish(FALSE)", None), ("TakeReport", None), ("ReportResult", None), ("FinishCompletion", done)]
        self.assertEqual([["Starter", "Open", "Rejected"]], self.project("starter-wins", STARTUP, HEALTHY, steps))

    def test_failed_starter_cannot_displace_a_worker_that_parked_the_successor(self):
        parked = r'IF send.phase = "Parked" /\ send.ticket /\ send.turn = 2 /\ send.place = 0 THEN send.receipt ELSE "lost"'
        claimed = r'IF send.started /\ send.place = 2 /\ ~send.ticket THEN "retry" ELSE "wrong-turn"'
        steps = [("TakeWrapper", None), ("StartWrapper", None), ("CacheTurn", None), ("StarterLosesExit", None),
                 ("PickUpInitial", None), ("EnterProvider", None), ('ReplyWith("Temporary")', None),
                 ("ReleaseWith(TRUE,TRUE)", parked), ("Publish(FALSE)", parked),
                 ("TimerResponds(TRUE)", None), ("CallRetryExecutor", None), ("EnterProvider", claimed)]
        self.assertEqual([["Temporary", "Temporary", "retry"]], self.project("successor", STARTUP, HEALTHY, steps))

    def test_failed_retry_starter_can_claim_exit_after_stop_but_cannot_replace_the_result(self):
        held = r'IF send.place = 2 /\ send.workerOwed /\ ~send.reportOwed THEN send.result ELSE "lost-place"'
        returned = r'IF send.place = 0 /\ ~send.workerOwed /\ handoff.active THEN "free" ELSE "leaked"'
        done = r'IF Finished /\ send.receipt = "Temporary" /\ send.entries = {1} THEN send.result ELSE "unexpected-entry"'
        steps = FIRST_RETRY + [("TakeWrapper", None), ("StopOrDeadline", None), ("TakeReport", held),
                               ("StarterWinsExit", held), ("RetirementCallback", held), ("PhysicalReturn", returned),
                               ("ExecutorResponds(FALSE)", None), ("ReportResult", None), ("FinishCompletion", done)]
        self.assertEqual([["Stopped", "Stopped", "Stopped", "free", "Stopped"]],
                         self.project("stopped-starter", STARTUP, HEALTHY, steps))

    def test_retired_retry_keeps_the_place_and_ticket_if_the_executor_returns_first(self):
        pending = r'IF send.place = 2 /\ send.ticket /\ send.reportOwed /\ ~send.workerOwed THEN "pending" ELSE "early-release"'
        released = r'IF send.place = 0 /\ ~send.ticket /\ ~send.reportOwed THEN "free" ELSE "held"'
        done = r'IF Finished /\ send.receipt = "Temporary" /\ send.entries = {1} /\ send.decisions = 1 THEN send.result ELSE "lost"'
        skip = [("SkipStale", None), ("SkipExit", None)]
        reject = [("ExecutorResponds(FALSE)", None)]
        for owner, steps in (
                ("worker", CACHED_RETRY + reject + skip),
                ("stop", CACHED_RETRY + [("StopOrDeadline", None)] + reject + skip),
                ("peer", FIRST_RETRY + [("ExecutorResponds(TRUE)", None), ("RemoveByPeer", None),
                                        ("PeerWinsExit", None), ("RetirementCallback", None)])):
            with self.subTest(owner=owner):
                steps = steps + [("PhysicalReturn", pending), ("TakeReport", released),
                                 ("ReportResult", None), ("FinishCompletion", done)]
                outcome = "Stopped" if owner == "stop" else "ResumeFailed"
                self.assertEqual([["pending", "free", outcome]],
                                 self.project("retry-exit-first-" + owner, STARTUP, HEALTHY, steps))

    def test_retry_worker_claim_before_the_factory_rejection_can_still_send(self):
        claimed = r'IF send.started /\ send.ticket /\ ~send.reportOwed /\ send.place = 2 THEN send.result ELSE "lost"'
        done = r'IF Finished /\ send.entries = {1,2} /\ send.decisions = 1 /\ send.result = "Result" THEN send.receipt ELSE "lost"'
        steps = CACHED_RETRY + [("PickUpRetry", claimed), ("ExecutorResponds(FALSE)", claimed),
                                ("ReleaseRetryTicket", None), ("EnterProvider", None), ('ReplyWith("Accepted")', None),
                                ("ReleaseWith(TRUE,FALSE)", None), ("TakeReport", None), ("ReportResult", None),
                                ("FinishCompletion", None), ("WorkerExit", done)]
        self.assertEqual([["Open", "Open", "Accepted"]], self.project("retry-claim-first", STARTUP, HEALTHY, steps))

    def test_stopped_retry_can_leave_the_executor_before_execute_returns(self):
        # A stop can remove an already queued wrapper. If removal misses,
        # a worker may take the retired wrapper even after notification.
        stop = [("StopOrDeadline", None)]
        read = [("TakeWrapper", None), ("StartWrapper", None)]
        skip = [("CacheTurn", None), ("SkipExit", None)]
        report = [("TakeReport", None), ("ReportResult", None), ("FinishCompletion", None)]
        pending = r'IF handoff.active /\ send.place = 2 /\ send.reportOwed /\ ~send.workerOwed THEN "report" ELSE "wrong-owner"'
        free = r'IF handoff.active /\ ~send.workerOwed /\ send.place = 0 THEN "free" ELSE "leaked"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {1} /\ send.receipt = "Temporary" THEN send.result ELSE "lost"'
        for owner, exit_steps in (
                ("withdraw", [("WithdrawTurn", pending)]),
                ("pickup", read + skip + [("PhysicalReturn", pending)])):
            with self.subTest(owner=owner):
                steps = FIRST_RETRY + stop + exit_steps + report[:-1]
                steps += [("FinishCompletion", free), ("ExecutorResponds(FALSE)", done)]
                self.assertEqual([["report", "free", "Stopped"]],
                                 self.project("before-reply-" + owner, STARTUP, HEALTHY, steps))
        for owner, exit_steps in (
                ("pickup", read + skip),
                ("startup", [("StarterWinsExit", None), ("RetirementCallback", None)])):
            with self.subTest(owner=owner):
                steps = FIRST_RETRY + stop + report + exit_steps + [("PhysicalReturn", free),
                                                                    ("ExecutorResponds(FALSE)", done)]
                self.assertEqual([["free", "Stopped"]],
                                 self.project("after-completion-" + owner, STARTUP, HEALTHY, steps))

    def test_factory_throws_after_the_report_but_before_the_worker_reads_the_task(self):
        held = r'IF send.place = 2 /\ send.workerOwed /\ ~send.ticket /\ send.owners = {} THEN send.result ELSE "lost"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {1} THEN send.receipt ELSE "lost"'
        steps = FIRST_RETRY + [("TakeWrapper", None), ("StartWrapper", None), ("StopOrDeadline", None),
                               ("TakeReport", None), ("ReportResult", None), ("FinishCompletion", held),
                               ("StarterLosesExit", held), ("ExecutorResponds(FALSE)", held),
                               ("CacheTurn", None), ("SkipExit", None), ("PhysicalReturn", done)]
        self.assertEqual([["Stopped", "Stopped", "Stopped", "Temporary"]],
                         self.project("late-factory", STARTUP, HEALTHY, steps))

    def test_stop_of_a_published_task_can_race_a_worker_taking_it_before_removal(self):
        pending = r'IF send.reportOwed /\ ~send.workerOwed /\ send.place = send.turn THEN "report" ELSE "wrong-owner"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.turn \notin send.entries THEN send.result ELSE "lost"'
        for owner, queued in (("initial", [("Publish(TRUE)", None)]),
                              ("retry", FIRST_RETRY + [("ExecutorResponds(TRUE)", None)])):
            with self.subTest(owner=owner):
                steps = queued + [("StopOrDeadline", None), ("TakeWrapper", None), ("StartWrapper", None),
                                  ("CacheTurn", None), ("SkipExit", None), ("PhysicalReturn", pending),
                                  ("TakeReport", None), ("ReportResult", None), ("FinishCompletion", done)]
                self.assertEqual([["report", "Stopped"]], self.project("published-" + owner, STARTUP, HEALTHY, steps))

    def test_stopped_or_failed_retry_after_the_worker_took_its_task(self):
        held = r'IF send.phase = "Done" /\ send.owners = {} /\ ~send.ticket /\ send.workerOwed /\ ~send.reportOwed /\ send.receipt = "Temporary" /\ send.place = send.turn THEN send.result ELSE "wrong-owner"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.receipt = "Temporary" /\ send.entries = 1..(send.turn-1) THEN send.result ELSE "unexpected-entry"'
        # A failed startup initiates the report. When a stop wins, the
        # reporter can finish before the factory on the other thread throws.
        report = [("TakeReport", None), ("ReportResult", None), ("FinishCompletion", held)]
        stop = [("StopOrDeadline", None)]
        lose = [("StarterLosesExit", None)]
        reply = [("ExecutorResponds(FALSE)", None)]
        read = [("CacheTurn", None)]
        skip = [("SkipStale", None)]
        orders = {
            "before-read": lose + stop + report + reply + read,
            "after-read": read + stop + report + lose + reply + skip,
            "failure": read + lose + reply + report + skip,
        }
        for turn, cause in product((2, 3), orders):
            with self.subTest(turn=turn, cause=cause):
                steps = [("Publish(TRUE)", None)]
                for attempt in range(1, turn):
                    if attempt > 1:
                        steps.append(("ExecutorResponds(TRUE)", None))
                    steps += [("EnterProvider", None), ('ReplyWith("Temporary")', None),
                              ("ReleaseWith(TRUE,TRUE)", None), ("TimerResponds(TRUE)", None),
                              ("CallRetryExecutor", None)]
                steps += [("TakeWrapper", None), ("StartWrapper", None)]
                steps += orders[cause] + [("SkipExit", None), ("PhysicalReturn", done)]
                result = "ResumeFailed" if cause == "failure" else "Stopped"
                self.assertEqual([[result, result]], self.project(f"retry-{turn}-{cause}", STARTUP, HEALTHY, steps))

    def test_initial_stop_waits_for_executor_acknowledgement(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt", "InitialStopWaits")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        pending = 'IF send.phase = "Publishing" /\\ send.stopped /\\ send.result = "Open" /\\ send.place = 1 /\\ ~send.reportOwed THEN "pending/held" ELSE "published-too-soon"'
        acked = 'IF send.phase = "Reporting" /\\ send.result = "Stopped" /\\ send.reportOwed THEN "stopped/held" ELSE "wrong-result"'
        free = 'IF Finished THEN "done/free" ELSE "unfinished"'
        self.assertEqual([["pending/held"]],
                         self.project("initial-stop-pending", spec, constants, [("StopOrDeadline", pending)]))
        steps = [("StopOrDeadline", pending), ("Publish(TRUE)", acked),
                 ("WithdrawTurn", None), ("TakeReport", None), ("ReportResult", None),
                 ("FinishCompletion", free)]
        self.assertEqual([["pending/held", "stopped/held", "done/free"]],
                         self.project("initial-stop-true", spec, constants, steps))

    def test_direct_startup_failure_frees_the_place_before_synchronous_notification(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt StartupOwnership StartupResult",
                             "InitialStopWaits InitialReplyIsHarmless SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        released = r'IF handoff.initialPending /\ send.result = "Open" /\ send.place = 0 /\ ~send.workerOwed /\ ~send.reportOwed THEN "free" ELSE "held"'
        synchronous = r'IF ~handoff.initialPending /\ send.phase = "Reporting" /\ ~send.started /\ ~send.reportOwed /\ send.place = 0 THEN send.result ELSE "deferred"'
        observer = r'IF send.phase = "Notifying" /\ send.owners = {"A"} /\ send.place = 0 THEN "observer/free" ELSE "wrong-owner"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {} THEN send.result ELSE "unfinished"'
        for cause, stop in product(("Factory", "Capacity"), ("before", "after-release", "none")):
            with self.subTest(cause=cause, stop=stop):
                steps = [(f'RejectInitial("{cause}")', released)]
                if stop != "none":
                    steps.insert(int(stop == "after-release"), ("StopOrDeadline", None))
                steps += [("Publish(FALSE)", synchronous), ("TakeReport", observer),
                          ("ReportResult", None), ("FinishCompletion", done)]
                result = "Rejected" if cause == "Factory" else "Capacity" if stop == "none" else "Stopped"
                name = "initial-stop-false" if (cause, stop) == ("Capacity", "before") else f"direct-{cause}-{stop}"
                self.assertEqual([["free", result, "observer/free", result]],
                                 self.project(name, spec, constants, steps))

    def test_stranded_initial_can_complete_before_executor_exit_without_pickup(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt StartupOwnership StartupResult",
                             "InitialStopWaits InitialReplyIsHarmless StrandedExitFirst SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        claim = r'IF handoff.initialPending /\ ~send.started /\ send.workerOwed /\ send.reportOwed /\ send.place = 1 THEN send.result ELSE "missing-claim"'
        early = r'IF handoff.initialPending /\ send.phase = "Done" /\ send.workerOwed /\ ~send.reportOwed /\ send.place = 1 THEN "completed/held" ELSE "early-release"'
        deferred = r'IF send.reportOwed /\ ~send.workerOwed /\ send.place = 1 THEN "pending/held" ELSE "early-release"'
        free = r'IF send.place = 0 /\ ~send.workerOwed /\ ~send.reportOwed THEN "free" ELSE "leaked"'
        done = r'IF Finished /\ send.entries = {} /\ send.decisions = 1 THEN send.result ELSE "overwritten"'
        for stopped, first in product((False, True), ("executor", "reporter")):
            with self.subTest(stopped=stopped, first=first):
                steps = [("StopOrDeadline", None)] if stopped else []
                steps.append(("StrandInitial", claim))
                if first == "reporter":
                    steps += [("TakeReport", None), ("ReportResult", None), ("FinishCompletion", early),
                              ("WithdrawTurn", free), ("Publish(TRUE)", done)]
                else:
                    steps += [("WithdrawTurn", deferred), ("Publish(TRUE)", None), ("TakeReport", free),
                              ("ReportResult", None), ("FinishCompletion", done)]
                result = "Stopped" if stopped else "WorkerLost"
                first_ack = "completed/held" if first == "reporter" else "pending/held"
                self.assertEqual([[result, first_ack, "free", result]],
                                 self.project(f"stranded-{stopped}-{first}", spec, constants, steps))

    def test_published_initial_worker_checks_stop_before_submitting(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt OneCleanupPerEntry WorkerHeldThroughCompletion",
                             "InitialStopWaits InitialReplyIsHarmless SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        picked = r'IF ~handoff.initialPending /\ send.started /\ send.place = 1 THEN "picked" ELSE "wrong-owner"'
        pending = r'IF send.stopped /\ send.result = "Open" /\ ~send.reportOwed THEN "pending" ELSE "premature"'
        observer = r'IF send.result = "Stopped" /\ send.workerOwed /\ ~send.reportOwed /\ send.place = 1 THEN "worker/held" ELSE "wrong-reporter"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {} THEN "free" ELSE "unexpected-entry"'
        steps = [("Publish(TRUE)", None), ("PickUpInitial", picked), ("StopOrDeadline", pending),
                 ("CheckStopped", None), ("TakeReport", observer), ("ReportResult", None),
                 ("FinishCompletion", None), ("WorkerExit", done)]
        self.assertEqual([["picked", "pending", "worker/held", "free"]],
                         self.project("published-initial-stop", spec, constants, steps))

    def test_peer_retires_an_already_published_initial_turn(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt StartupOwnership StartupResult",
                             "InitialStopWaits InitialReplyIsHarmless StrandedExitFirst SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        claimed = r'IF ~handoff.initialPending /\ ~send.started /\ send.reportOwed /\ send.workerOwed THEN send.result ELSE "wrong-owner"'
        pending = r'IF ~send.workerOwed /\ send.reportOwed /\ send.place = 1 THEN "pending/held" ELSE "early-release"'
        observer = r'IF send.place = 0 /\ ~send.reportOwed THEN "observer/free" ELSE "leaked"'
        done = r'IF Finished /\ send.decisions = 1 /\ send.entries = {} THEN send.result ELSE "unfinished"'
        steps = [("Publish(TRUE)", None), ("StrandInitial", claimed), ("WithdrawTurn", pending),
                 ("TakeReport", observer), ("ReportResult", None), ("FinishCompletion", done)]
        self.assertEqual([["WorkerLost", "pending/held", "observer/free", "WorkerLost"]],
                         self.project("published-initial-stranded", spec, constants, steps))

    def test_peer_can_still_owe_exit_after_the_submitter_returns_or_throws(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt StartupOwnership StartupResult",
                             "InitialReplyIsHarmless StrandedExitFirst SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        before = r'IF handoff.initialPending /\ send.workerOwed /\ send.place = 1 /\ send.phase = "Done" THEN send.result ELSE "premature"'
        after = r'IF ~handoff.initialPending /\ send.workerOwed /\ send.place = 1 /\ ~send.reportOwed THEN send.result ELSE "wrong-owner"'
        free = r'IF Finished /\ send.decisions = 1 /\ send.entries = {} THEN "free" ELSE "leaked"'
        for returned in ("TRUE", "FALSE"):
            with self.subTest(returned=returned):
                steps = [("StrandByPeer", None), ("TakeReport", None), ("ReportResult", None),
                         ("FinishCompletion", before), (f"Publish({returned})", after), ("WithdrawTurn", free)]
                self.assertEqual([["WorkerLost", "WorkerLost", "free"]],
                                 self.project("peer-during-startup-" + returned.lower(), spec, constants, steps))

    def test_picked_retry_releases_its_ticket_before_stop_check_and_keeps_the_worker(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt OneCleanupPerEntry WorkerHeldThroughCompletion",
                             "StaleReplyIsHarmless SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        pickup = r'IF send.started /\ send.ticket /\ send.place = 2 THEN "picked" ELSE "missed-pickup"'
        recheck = r'IF send.stopped /\ send.result = "Open" /\ ~send.ticket /\ send.place = 2 /\ send.receipt = "Temporary" THEN "free-ticket/held-worker" ELSE "lost-refusal"'
        observer = r'IF send.result = "Stopped" /\ ~send.reportOwed /\ send.workerOwed /\ send.place = 2 /\ send.entries = {1} THEN "worker/451" ELSE "wrong-reporter"'
        done = r'IF Finished /\ send.receipt = "Temporary" /\ send.entries = {1} /\ send.decisions = 1 THEN "free/451" ELSE "lost"'
        for inline, stop_first in product((False, True), repeat=2):
            with self.subTest(inline=inline, stop_first=stop_first):
                steps = [("Publish(TRUE)", None), ("EnterProvider", None), ('ReplyWith("Temporary")', None),
                         ("ReleaseWith(TRUE,TRUE)", None), ("TimerResponds(TRUE)", None), ("CallRetryExecutor", None)]
                if not inline:
                    steps.append(("ExecutorResponds(TRUE)", None))
                steps.append(("PickUpRetry", pickup))
                order = ("StopOrDeadline", "ReleaseRetryTicket") if stop_first else ("ReleaseRetryTicket", "StopOrDeadline")
                steps += [(order[0], None), (order[1], recheck), ("CheckStopped", None), ("TakeReport", observer),
                          ("ReportResult", None), ("FinishCompletion", None)]
                if inline:
                    steps.append(("ExecutorResponds(FALSE)", None))
                steps.append(("WorkerExit", done))
                self.assertEqual([["picked", "free-ticket/held-worker", "worker/451", "free/451"]],
                                 self.project(f"picked-retry-{inline}-{stop_first}", spec, constants, steps))

    def test_initial_inline_completion_precedes_executor_return_or_throw(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt OneCleanupPerEntry WorkerHeldThroughCompletion",
                             "InitialStopWaits InitialReplyIsHarmless SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        before_return = 'IF handoff.initialPending /\\ send.phase = "Done" /\\ send.place = 0 /\\ send.receipt = "Accepted" THEN "accepted/before-return" ELSE "wrong-boundary"'
        after_return = 'IF Finished /\\ send.result = "Result" /\\ send.receipt = "Accepted" /\\ send.decisions = 1 THEN "accepted/once" ELSE "overwritten"'
        for accepted in ("TRUE", "FALSE"):
            with self.subTest(accepted=accepted):
                steps = [("PickUpInitial", None), ("EnterProvider", None), ('ReplyWith("Accepted")', None),
                         ("ReleaseWith(TRUE,FALSE)", None), ("TakeReport", None), ("ReportResult", None),
                         ("FinishCompletion", None), ("WorkerExit", before_return),
                         (f"Publish({accepted})", after_return)]
                self.assertEqual([["accepted/before-return", "accepted/once"]],
                                 self.project("initial-inline-" + accepted.lower(), spec, constants, steps))

    def test_initial_pickup_acknowledges_a_stop_without_entering_the_provider(self):
        spec = Specification("SendRetry", ("SendRetry",), "Init", "vars", "[Next]_vars",
                             "TurnOwnership SingleDecision StopAndReceipt OneCleanupPerEntry WorkerHeldThroughCompletion",
                             "InitialStopWaits InitialReplyIsHarmless SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
        picked = 'IF handoff.initialPending /\\ send.result = "Stopped" /\\ send.started /\\ send.entries = {} THEN "stopped/picked" ELSE "wrong-boundary"'
        complete = 'IF send.phase = "Done" /\\ send.place = 0 /\\ send.entries = {} /\\ handoff.initialPending THEN "stopped/before-return" ELSE "wrong-entry"'
        settled = 'IF Finished /\\ send.result = "Stopped" /\\ send.decisions = 1 THEN "stopped/once" ELSE "overwritten"'
        steps = [("StopOrDeadline", None), ("PickUpInitial", picked), ("TakeReport", None),
                 ("ReportResult", None), ("FinishCompletion", None), ("WorkerExit", complete),
                 ("Publish(FALSE)", settled)]
        self.assertEqual([["stopped/picked", "stopped/before-return", "stopped/once"]],
                         self.project("initial-stopped-pickup", spec, constants, steps))

    def test_failed_retry_keeps_capacity_until_the_second_acknowledgement(self):
        spec = Specification("RetryWorkerJoin", ("SendRetry", "Admission", "WorkerReplacement", "RetryWorkerJoin"),
                             "Begin", "allVars", "[Advance]_allVars", "Safe RetryPlace", "SubmissionSafety")
        constants = {"Guard": "All", "StopOverridesAcceptance": False,
                     "ReleaseBeforeReporting": False, "Fault": "none"}
        starts = {
            "startup": "Submit Upload Refuse Park Fire Busy Block ExpireWorker Return ChargeRetry FailHandoff",
            "decline": "Submit Upload Refuse Park Fire Busy Block Return QueueRetry Crash Decline",
            "throw": "Submit Upload Refuse Park Fire Busy Block Return QueueRetry Crash Throw",
            "cancel": "Submit Upload Refuse Park Fire Busy Block Return QueueRetry CancelRetry Crash",
        }
        ready = "Ready"
        held = 'IF send.workerOwed /\\ ~send.reportOwed /\\ "retry" \\in admitted /\\ "retry" \\notin reporting /\\ releases = 0 THEN "report-first/held" ELSE "wrong-owner"'
        returned = 'IF ~send.workerOwed /\\ send.place = 0 /\\ "retry" \\notin admitted /\\ releases = 1 THEN "returned-once" ELSE "wrong-release"'
        for mode, completion_first in product(starts, (False, True)):
            with self.subTest(mode=mode, completion_first=completion_first):
                steps = [(step, None) for step in starts[mode].split()] + [(ready, None), ("Report", held)]
                if completion_first:
                    steps += [("Notify", None), ("Complete", None), ("Leave", None)]
                steps += [("Detach", returned)]
                if not completion_first:
                    steps += [("Notify", None), ("Complete", None), ("Leave", None)]
                steps += [("Ask", None), ("Reserve", None), ("Compete", None), ("Respond", "Restored")]
                self.assertEqual([["report-first/held", "returned-once", "two"]],
                                 self.project("retry-report-first-" + mode + "-" + str(completion_first).lower(), spec, constants, steps))


if __name__ == "__main__":
    unittest.main()
