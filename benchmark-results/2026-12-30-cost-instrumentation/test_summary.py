"""A completed process is insufficient evidence when observations are missing or failed."""
import copy
import unittest
from summarize import validate_result


def fixture():
    return {"question_failures": 0, "rows": [{"reader_tokens_in": 12, "search_ms": 1.0} for _ in range(3)],
        "cost": {"execution_version": 3, "unfilled": [], "excused": {}, "providers_by_role": {"reader": "local"},
            "preflight_calls_by_role": {"reader": 0}, "hosted_calls": {}, "hosted_calls_by_role": {"reader": 0}, "local_calls": {"model": 3},
            "local_calls_by_role": {"reader": 3}, "tokens_by_role": {"reader": {"calls": 3}},
            "reader_tokens_in_n": 3, "reader_tokens_in_mean": 12, "store_rejections": 0,
            "ingest_wall_s": 2.0, "ingest_turns": 15, "search_ms": {"n": 3, "p50": 1, "p95": 2},
            "server_calls": {"factsCalls": "0", "rerankCalls": "0", "summarizerCalls": "0"}}}


class SummaryTest(unittest.TestCase):
    def test_native_f1_counts_reader_probe_without_inventing_judge(self):
        result = fixture()
        result['config'] = {'judge_mode': 'f1'}
        with self.assertRaisesRegex(ValueError, 'preflight'):
            validate_result(result)
        result['cost']['preflight_calls_by_role']['reader'] = 1
        result['cost']['local_calls']['model'] = 4
        result['cost']['local_calls_by_role']['reader'] = 4
        result['cost']['tokens_by_role']['reader']['calls'] = 4
        self.assertEqual(4, validate_result(result)['local_calls_total'])

    def test_completed_local_observations_include_zero_hosted_cost(self):
        self.assertEqual(0, validate_result(fixture())["hosted_calls_total"])
        self.assertEqual(3, validate_result(fixture())["local_calls_total"])

    def test_partial_failed_and_unmeasured_results_refuse(self):
        for change in (lambda r: r["rows"].pop(), lambda r: r.update(question_failures=1),
                       lambda r: r["rows"][0].update(failed="timeout"),
                       lambda r: r["cost"].update(ingest_wall_s=None),
                       lambda r: r["cost"].update(hosted_calls={"remote": 1}),
                       lambda r: r["cost"].update(local_calls={"model": 2}),
                       lambda r: r["cost"].update(store_rejections=1),
                       lambda r: r["cost"].update(unfilled=["server_calls"]),
                       lambda r: r["cost"].update(excused={"search_ms": "missing"})):
            result = copy.deepcopy(fixture())
            change(result)
            with self.subTest(result=result), self.assertRaises(ValueError):
                validate_result(result)


if __name__ == "__main__":
    unittest.main()
