"""Keep the experiment's assertions stricter than its friendly example output."""
import unittest
from unittest.mock import patch

from scenario import verify_submission_evidence
from applications_scenario import (
    prove_shared_limits_do_not_starve_urgent_work,
    prove_statement_gets_its_turn,
    result_write_failed_for,
)


class SubmissionEvidenceTest(unittest.TestCase):
    def test_partial_acceptance_and_unknown_acceptance_cannot_be_swapped(self):
        for kind, wrong_status in (("partial", "UNKNOWN"), ("unknown", "PARTIALLY_ACCEPTED")):
            with self.subTest(kind=kind), self.assertRaises(AssertionError):
                verify_submission_evidence(kind, {"state": "HELD", "submission_status": wrong_status})

    def test_expected_partial_receipt_keeps_the_accepted_recipient(self):
        verify_submission_evidence("partial", {"state": "HELD", "submission_status": "PARTIALLY_ACCEPTED", "accepted": "reader@example.test"})

    def test_expected_unknown_receipt_does_not_invent_accepted_recipients(self):
        verify_submission_evidence("unknown", {"state": "HELD", "submission_status": "UNKNOWN", "accepted": ""})
        with self.assertRaises(AssertionError):
            verify_submission_evidence("unknown", {"state": "HELD", "submission_status": "UNKNOWN", "accepted": "reader@example.test"})

    def test_success_requires_a_successful_operation_and_accepted_receipt(self):
        verify_submission_evidence("happy", {"state": "SUBMITTED", "submission_status": "ACCEPTED", "accepted": "reader@example.test"})
        with self.assertRaises(AssertionError):
            verify_submission_evidence("happy", {"state": "SUBMITTED", "submission_status": "UNKNOWN"})

    def test_an_old_result_failure_cannot_prove_this_jobs_failure_was_visible(self):
        events = [{"kind": "RESULT_WRITE_FAILED", "detail": "requestId=old_job; attemptId=older; failure"}]
        self.assertFalse(result_write_failed_for(events, "new_job"))
        events.append({"kind": "RESULT_WRITE_FAILED", "detail": "requestId=new_job; attemptId=current; failure"})
        self.assertTrue(result_write_failed_for(events, "new_job"))

    def test_statement_evidence_requires_the_right_request_ids_and_no_duplicate_charges(self):
        def ledger(*rows):
            return [{"workload": "ROUTINE", "request_id": "run_" + job, "recipients": cost} for job, cost in rows]

        seed = ("seed", 1)
        invoice = ("invoice", 1)
        statement = ("statement", 2)
        later = ("later", 1)
        first = ledger(seed, invoice)
        second = ledger(seed, invoice, statement)
        final = ledger(seed, invoice, statement, later)

        def run_with(*snapshots):
            evidence = iter(snapshots)

            def respond(url, *args):
                if url.endswith("/limits") and not args:
                    return next(evidence)
                return []

            with patch("applications_scenario.await_value"), patch("applications_scenario.request", side_effect=respond):
                return prove_statement_gets_its_turn("run")

        self.assertEqual([1, 1, 2, 1], run_with(first, second, final))
        with self.assertRaises(AssertionError):
            run_with(ledger(seed, later), second, final)
        with self.assertRaises(AssertionError):
            run_with(first, ledger(seed, invoice, later), final)
        with self.assertRaises(AssertionError):
            run_with(first, second, final + ledger(later))

    def test_bulk_archive_proof_uses_an_actually_submitted_job_not_enqueue_order(self):
        rows = [{"id": "current_bulk_0", "state": "CLAIMED"}, {"id": "current_bulk_2", "state": "SUBMITTED", "submitted_attempt_id": "second"},
                {"id": "current_bulk_4", "state": "SUBMITTED"}]
        proof = {"sameBytes": True, "verification": "VERIFIED", "readable": True, "attemptId": "second"}

        def respond(url, data=None, headers=None):
            if data is not None:
                return []
            if url.endswith("/limits"):
                return [{"workload": "BULK"}, {"workload": "BULK"}]
            self.assertTrue(url.endswith("/archive-proof?id=current_bulk_2"), url)
            return proof

        with patch("applications_scenario.await_value", return_value=rows), patch("applications_scenario.request", side_effect=respond) as request:
            self.assertEqual(proof, prove_shared_limits_do_not_starve_urgent_work("current"))
            bulk_inputs = [call.args[0] for call in request.call_args_list if "/jobs?id=current_bulk_" in call.args[0]]
            self.assertEqual(6, len(bulk_inputs))
            self.assertTrue(all(url.endswith("&workload=BULK&scenario=protected") for url in bulk_inputs))


if __name__ == "__main__":
    unittest.main()
