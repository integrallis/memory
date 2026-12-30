"""Exercise the actual CI command with product and harness JUnit reports."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

from check_e2e_results import SCENARIO_SUITE


class ScenarioResultsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.reports = Path(self.temp.name)

    def report(self, name, statuses=("passed",), filename=None):
        suite = ET.Element("testsuite", name=name, tests=str(len(statuses)),
                           skipped=str(statuses.count("skipped")),
                           failures=str(statuses.count("failure")),
                           errors=str(statuses.count("error")))
        for index, status in enumerate(statuses):
            case = ET.SubElement(suite, "testcase", name=f"case-{index}")
            if status != "passed":
                ET.SubElement(case, status)
        path = self.reports / (filename or f"TEST-{name}.xml")
        ET.ElementTree(suite).write(path, encoding="utf-8")
        return path

    def check(self):
        return subprocess.run(
            [sys.executable, str(Path(__file__).with_name("check_e2e_results.py")),
             str(self.reports)], text=True, capture_output=True, check=False)

    def test_harness_only_is_not_a_product_run(self):
        self.report("com.integrallis.memory.e2e.HarnessTest")
        result = self.check()
        self.assertEqual(1, result.returncode)
        self.assertIn("No product scenarios executed", result.stderr)

    def test_missing_empty_and_skipped_product_runs_fail_even_with_harness(self):
        self.assertEqual(1, self.check().returncode)
        self.report("HarnessTest")
        for statuses in ((), ("skipped", "skipped")):
            with self.subTest(statuses=statuses):
                self.report(SCENARIO_SUITE, statuses)
                self.assertEqual(1, self.check().returncode)

    def test_failure_or_error_in_either_suite_is_fatal(self):
        for suite in (SCENARIO_SUITE, "HarnessTest"):
            for status in ("failure", "error"):
                with self.subTest(suite=suite, status=status):
                    self.report(SCENARIO_SUITE)
                    self.report("HarnessTest")
                    self.report(suite, (status,))
                    self.assertEqual(1, self.check().returncode)

    def test_success_counts_product_scenarios_separately(self):
        self.report(SCENARIO_SUITE, ("passed", "passed", "skipped"))
        self.report("HarnessTest", ("passed", "passed", "passed", "passed"))
        result = self.check()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("Product scenarios: 3 total, 2 executed, 1 skipped", result.stdout)
        self.assertIn("Harness tests: 4 total", result.stdout)

    def test_nonstandard_junit_filename_cannot_hide_a_failure(self):
        self.report(SCENARIO_SUITE)
        self.report("HarnessTest", ("failure",), filename="custom-report.xml")
        self.assertEqual(1, self.check().returncode)

    def test_report_filename_cannot_impersonate_the_product_suite(self):
        self.report("HarnessTest", filename=f"TEST-{SCENARIO_SUITE}.xml")
        self.assertEqual(1, self.check().returncode)

    def test_malformed_report_is_fatal_even_with_passing_product_scenarios(self):
        self.report(SCENARIO_SUITE)
        (self.reports / "TEST-Harness.xml").write_text("<testsuite", encoding="utf-8")
        self.assertEqual(1, self.check().returncode)

    def test_missing_invalid_or_inconsistent_counters_fail(self):
        for value in (None, "not-a-number", "-1", "5"):
            with self.subTest(value=value):
                path = self.report(SCENARIO_SUITE)
                root = ET.parse(path).getroot()
                if value is None:
                    del root.attrib["tests"]
                else:
                    root.set("tests", value)
                ET.ElementTree(root).write(path)
                self.assertEqual(1, self.check().returncode)

    def test_duplicate_product_report_is_rejected(self):
        self.report(SCENARIO_SUITE)
        self.report(SCENARIO_SUITE, filename="TEST-duplicate.xml")
        self.assertEqual(1, self.check().returncode)


if __name__ == "__main__":
    unittest.main()
