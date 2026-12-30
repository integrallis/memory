#!/usr/bin/env python3
"""Interrupted LongMemEval runs retain counters and one verdict per checkpointed question (#248).
Uses the existing fake server/vendor: no network, model, or spend.
"""
import contextlib
import io
import json
from pathlib import Path
import tempfile
from unittest.mock import patch

import check_cost_block as fake


class DriftingRetryVendor(fake.FakeOpenAI):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.failed_once = False

    def create(self, model, messages, **kwargs):
        if messages == [{"role": "user", "content": "Say OK."}]:
            return super().create(model, messages, **kwargs)
        if not self.failed_once:
            self.failed_once = True
            raise RuntimeError("injected first-attempt failure")
        result = super().create(model, messages, **kwargs)
        result.model = "drifted-" + model
        return result


def interrupted(out, server, search, extra=()):
    server.interrupt_at_search = search
    try:
        fake.run_main(fake.lme.main, fake.lme_args(str(out), ["--checkpoint-every", "2", "--judge-mode", "both", *extra]))
    except fake.Interrupt:
        pass
    else:
        raise AssertionError("expected injected interruption")
    checkpoint = next(out.glob("partial_*.json"))
    return checkpoint, json.loads(checkpoint.read_text())


def assert_jsonl(out, rows):
    expected = [r for r in rows if r.get("hypothesis") is not None and not r.get("failed")]
    for name in ("hypotheses_fake.jsonl", "judged_fake.jsonl"):
        actual = [json.loads(line) for line in (out / name).read_text().splitlines()]
        assert [r["question_id"] for r in actual] == [r["question_id"] for r in expected], (name, actual)
        assert [r["hypothesis"] for r in actual] == [r["hypothesis"] for r in expected]
        if name.startswith("judged"):
            assert [r["autoeval_label"]["label"] for r in actual] == [r["label"] for r in expected]


def check_resume():
    server = fake.FakeServer()
    fake.install(server)
    data = [fake.lme_entry(i) for i in range(5)]
    with tempfile.TemporaryDirectory() as directory, patch.object(fake.lme, "load_dataset", return_value=(data, "0" * 64)):
        out = Path(directory)
        with patch.object(fake.openai, "OpenAI", DriftingRetryVendor):
            checkpoint, first = interrupted(out, server, 4)
        assert len(first["rows"]) == 2
        # The third question was appended after the checkpoint. Include a torn last line too;
        # the checkpoint, not a partially written export, is the authoritative state.
        with (out / "hypotheses_fake.jsonl").open("a") as f:
            f.write('{"question_id":')
        (out / "judged_fake.jsonl").unlink()
        checkpoint, second = interrupted(out, server, 7, ["--resume", str(checkpoint)])
        assert len(second["rows"]) == 4
        assert_jsonl(out, second["rows"])
        for key in ("reader_models_resolved", "judge_models_resolved", "sufficiency_judge_models_resolved"):
            expected = dict(first[key])
            configured = fake.READER if key == "reader_models_resolved" else fake.JUDGES[fake.lme.main]
            # Reader and judge probe once on each invocation, including a resumed one.
            # The sufficiency role has no separate probe.
            expected[configured] = expected.get(configured, 0) + 2 + (key != "sufficiency_judge_models_resolved")
            assert second[key] == expected, (key, second[key], expected)
        server.interrupt_at_search = None
        console = io.StringIO()
        with contextlib.redirect_stdout(console):
            fake.run_main(fake.lme.main, fake.lme_args(str(out), ["--judge-mode", "both", "--resume", str(checkpoint)]))
        result = fake.final_result(str(out))
        assert_jsonl(out, result["rows"])
        assert len(result["rows"]) == 5
        for key in ("reader_models_resolved", "judge_models_resolved", "sufficiency_judge_models_resolved"):
            expected = dict(first[key])
            configured = fake.READER if key == "reader_models_resolved" else fake.JUDGES[fake.lme.main]
            expected[configured] = expected.get(configured, 0) + 3 + 2 * (key != "sufficiency_judge_models_resolved")
            assert result[key] == expected, (key, result[key], expected)
        for checkpointed, completed, probes in ((first, 2, 1), (second, 4, 2), (result, 5, 3)):
            cost = checkpointed["cost"]
            assert cost["preflight_calls_by_role"] == {"reader": probes, "judge": probes, "sufficiency": 0}
            assert cost["hosted_calls_by_role"] == {
                "reader": completed + probes, "judge": completed + probes, "sufficiency": completed}
            for role, count in cost["hosted_calls_by_role"].items():
                assert cost["tokens_by_role"][role]["calls"] == count
        for key in ("openai_retries", "judge_retries", "sufficiency_retries"):
            assert first[key] == second[key] == result[key] == 1, (key, first[key], second[key], result[key])
        assert "READER DRIFT" in console.getvalue()
        assert "JUDGE DRIFT" in console.getvalue()
    print("resume: two interruptions preserve model drift/retries and reconstruct exactly one verdict per question")


if __name__ == "__main__":
    check_resume()
