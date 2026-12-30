"""Call accounting must distinguish execution location, including resumed local runs."""
import sys
import unittest
import json
import tempfile
from unittest.mock import patch
from pathlib import Path
from types import SimpleNamespace

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "vps"))
import instruments
import summarize_replicates


class ExecutionCostTest(unittest.TestCase):
    def block(self, providers, prior=None, server=None):
        roles, resolved = {}, {}
        for role in providers:
            usage = instruments.Usage()
            usage.add(SimpleNamespace(usage=SimpleNamespace(prompt_tokens=12, completion_tokens=3)))
            roles[role] = usage
            # Same response model ID can be returned by either endpoint.
            resolved[role] = {"shared-name": 1}
        return instruments.cost_block(roles, resolved, [3.0], [{"reader_tokens_in": 12}],
            ingest={"seconds": .1, "turns_sent": 1, "store_rejections": 0},
            server_after=server or {"factsCalls": "0", "rerankCalls": "0", "summarizerCalls": "0",
                "factsRoute": "hosted (off)", "rerankRoute": "modeljars (off)", "summarizerRoute": "modeljars (off)"},
            providers=providers, prior=prior)

    def test_local_is_zero_hosted_and_not_missing(self):
        cost = self.block({"reader": "local", "judge": "local"})
        self.assertEqual({}, cost["hosted_calls"])
        self.assertEqual({"shared-name": 2}, cost["local_calls"])
        self.assertEqual([], cost["unfilled"])
        self.assertEqual(0, summarize_replicates.cost_fields(cost)["hosted_calls_total"])
        self.assertEqual(2, summarize_replicates.cost_fields(cost)["local_calls_total"])

    def test_mixed_roles_and_resume_preserve_both_counts_and_tokens(self):
        first = self.block({"reader": "local", "judge": "openai"})
        cost = self.block({"reader": "local", "judge": "openai"}, prior=first)
        self.assertEqual({"shared-name": 2}, cost["hosted_calls"])
        self.assertEqual({"shared-name": 2}, cost["local_calls"])
        self.assertEqual({"reader": 2, "judge": 0}, cost["local_calls_by_role"])
        self.assertEqual({"reader": 0, "judge": 2}, cost["hosted_calls_by_role"])
        self.assertEqual(24, cost["tokens_by_role"]["reader"]["prompt_tokens"])

    def test_server_local_extraction_is_not_hosted_and_off_stages_are_zero(self):
        cost = self.block({"reader": "local"}, server={"factsCalls": "3",
            "factsRoute": "modeljars/pure-java template=chatml", "rerankCalls": "",
            "rerankRoute": "modeljars (off)", "summarizerCalls": "",
            "summarizerRoute": "hosted (off)"})
        self.assertEqual("0", cost["server_hosted_calls"]["factsCalls"])
        self.assertEqual("3", cost["server_local_calls"]["factsCalls"])
        self.assertEqual("0", cost["server_calls"]["rerankCalls"])
        self.assertEqual([], cost["unfilled"])

    def test_enabled_stage_without_counter_is_unmeasured(self):
        cost = self.block({"reader": "local"}, server={"factsRoute": "modeljars/pure-java"})
        self.assertIn("server_calls", cost["unfilled"])
        self.assertIsNone(cost["server_local_calls"]["factsCalls"])

    def test_unknown_provider_refuses(self):
        with self.assertRaises(ValueError):
            self.block({"reader": "unknown"})

    def test_legacy_checkpoint_cannot_be_guessed_local_or_hosted(self):
        with self.assertRaisesRegex(ValueError, "legacy"):
            self.block({"reader": "local"}, prior={"hosted_calls": {"shared-name": 3}})

    def test_legacy_resume_refuses_before_probe_or_dataset_access(self):
        import run_longmemeval
        with tempfile.TemporaryDirectory() as temp:
            checkpoint = Path(temp) / "partial.json"
            checkpoint.write_text(json.dumps({"cost": {"execution_version": 2}}))
            with patch.object(sys, "argv", ["runner", "--resume", str(checkpoint)]), \
                 patch.object(run_longmemeval, "probe", side_effect=AssertionError("must not call")):
                with self.assertRaisesRegex(SystemExit, "legacy"):
                    run_longmemeval.main()

    def test_legacy_empty_counts_stay_unmeasured(self):
        self.assertEqual("n/a", summarize_replicates.cost_fields({"hosted_calls": {}})["hosted_calls_total"])


if __name__ == "__main__":
    unittest.main()
