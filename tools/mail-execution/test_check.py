"""A broken specification must never count as a successful negative control."""
import unittest

from check import check_result, action_trace


class CheckerContract(unittest.TestCase):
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
