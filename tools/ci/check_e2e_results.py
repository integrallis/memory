"""Require executed product scenarios, and keep harness failures fatal (#794)."""
import argparse
from dataclasses import dataclass
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


SCENARIO_SUITE = "com.integrallis.memory.e2e.ScenarioTest"
DEFAULT_REPORTS = Path("memory-e2e/build/test-results/e2eTest")


@dataclass
class Counts:
    tests: int = 0
    skipped: int = 0
    failures: int = 0
    errors: int = 0

    def add(self, other):
        self.tests += other.tests
        self.skipped += other.skipped
        self.failures += other.failures
        self.errors += other.errors


def read_report(path):
    root = ET.parse(path).getroot()
    if root.tag != "testsuite" or not root.get("name"):
        raise ValueError(f"{path.name}: expected a named JUnit testsuite")
    cases = root.findall("testcase")
    actual = Counts(
        len(cases),
        sum(case.find("skipped") is not None for case in cases),
        sum(case.find("failure") is not None for case in cases),
        sum(case.find("error") is not None for case in cases),
    )
    try:
        declared = Counts(*(int(root.attrib[field])
                            for field in ("tests", "skipped", "failures", "errors")))
    except (KeyError, ValueError) as error:
        raise ValueError(f"{path.name}: missing or invalid JUnit counters") from error
    if declared != actual:
        raise ValueError(f"{path.name}: JUnit counters do not match its test cases")
    return root.attrib["name"], actual


def check_reports(directory):
    scenarios, harness = Counts(), Counts()
    found_scenarios = False
    for path in sorted(directory.glob("TEST-*.xml")):
        name, counts = read_report(path)
        if name == SCENARIO_SUITE:
            if found_scenarios:
                raise ValueError("duplicate product-scenario report")
            found_scenarios = True
            scenarios = counts
        else:
            harness.add(counts)
    print(f"Product scenarios: {scenarios.tests} total, "
          f"{scenarios.tests - scenarios.skipped} executed, {scenarios.skipped} skipped")
    print(f"Harness tests: {harness.tests} total, {harness.skipped} skipped")
    failed = scenarios.failures + scenarios.errors + harness.failures + harness.errors
    print(f"Failures or errors: {failed}")
    if not found_scenarios or scenarios.tests == scenarios.skipped:
        print("No product scenarios executed", file=sys.stderr)
        return 1
    return 1 if failed else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports", nargs="?", type=Path, default=DEFAULT_REPORTS)
    args = parser.parse_args()
    try:
        return check_reports(args.reports)
    except (OSError, ET.ParseError, ValueError) as error:
        print(f"Invalid E2E results: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
