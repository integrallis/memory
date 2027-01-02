"""Arithmetic and text checks for the #447 scorer and report, with no model and no dataset.

Run: python3 -I test_record.py
"""

import json
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import report  # noqa: E402
import score  # noqa: E402


class WordTokenizer:
    """One token per word, the shape of a tokenizer call score.windows makes."""

    def __call__(self, text, add_special_tokens=True):
        return {"input_ids": text.split() + (["<s>", "</s>"] if add_special_tokens else [])}


def test_sentences():
    assert score.split_sentences("Amanda baked cookies. She will bring Jerry some.") == [
        "Amanda baked cookies.",
        "She will bring Jerry some.",
    ]
    assert score.split_sentences("- **Hannah** needs a number.\n2. Larry has it.\nok") == [
        "Hannah needs a number.",
        "Larry has it.",
    ]
    assert score.split_sentences("Mr. smith left at 3.30 p.m. today") == ["Mr. smith left at 3.30 p.m. today"]
    assert score.split_sentences("   \n") == []


def test_premise_matches_the_runner():
    assert score.premise_of(["A: hi", "B: yo"]) == "User: A: hi\nUser: B: yo\n"


def test_windows():
    lines = [f"S: w{i} w w w" for i in range(200)]  # 6 words per premise line
    assert score.windows(WordTokenizer(), lines[:10], "a b c") == [score.premise_of(lines[:10])]
    wins = score.windows(WordTokenizer(), lines, "a b c")
    assert len(wins) > 1
    covered = set()
    for w in wins:
        assert len(w.split()) <= score.WINDOW_TOKENS
        covered.update(w.splitlines())
    assert covered == set(score.premise_of(lines).splitlines())


def test_faithful():
    assert report.faithful({"status": "ok", "support": [0.5, 0.9]})
    assert not report.faithful({"status": "ok", "support": [0.49, 0.9]})
    assert not report.faithful({"status": "ok", "support": []})
    assert not report.faithful({"status": "blank"})
    assert not report.faithful(None)


def test_futility():
    items, gold, mine = [], [], []
    for d in report.DATASETS:
        for i in range(25):
            key = f"{d}:{i}"
            items.append({"key": key, "dataset": d, "lines": ["A: one two three four five six"]})
            gold.append({"key": key, "status": "ok", "support": [0.9]})
            # Gold is 1.00, so the screen's bar is 0.70: 18/25 = 0.72 continues, 17/25 = 0.68 stops.
            mine.append({"key": key, "status": "ok", "support": [0.9 if i < 18 else 0.1], "summary": "short"})
    with tempfile.TemporaryDirectory() as tmp:
        record = Path(tmp)
        (record / "scores").mkdir()
        (record / "scores" / "gold.jsonl").write_text("".join(json.dumps(r) + "\n" for r in gold))
        (record / "scores" / "m.jsonl").write_text("".join(json.dumps(r) + "\n" for r in mine))
        assert report.futility(items, record, "m") == []
        mine[17]["support"] = [0.1]
        mine[25 + 17]["summary"] = " ".join(["x"] * 50)
        mine[25 + 18]["summary"] = " ".join(["x"] * 50)
        mine[25 + 19]["summary"] = " ".join(["x"] * 50)
        (record / "scores" / "m.jsonl").write_text("".join(json.dumps(r) + "\n" for r in mine))
        stop = report.futility(items, record, "m")
        assert any(s.startswith("samsum: faithful 0.68") for s in stop), stop
        assert any(s.startswith("dialogsum: longer than the dialogue 0.12") for s in stop), stop


def test_bootstrap_brackets_the_difference():
    pairs = [(1, 1)] * 60 + [(1, 0)] * 10 + [(0, 1)] * 20 + [(0, 0)] * 10
    lo, hi = report.bootstrap(pairs)
    assert lo < -0.10 < hi and hi < 0.05, (lo, hi)


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
    print("ok")
