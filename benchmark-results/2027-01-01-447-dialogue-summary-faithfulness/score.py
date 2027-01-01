"""NLI faithfulness scores for the #447 dialogue-summary qualification (see PROTOCOL.md).

Usage:
  python -I score.py <items.jsonl> <arm> <summaries.jsonl|gold|shuffled> <out.jsonl>

Each summary is split into sentences (split_sentences). Each sentence is checked against the
premise, the conversation block the summarizer was shown, by the pinned NLI model: the sentence's
support is the largest entailment probability over the premise's windows. A premise that fits the
model with the sentence is one window; a longer one is cut into windows of whole lines. One row per
item is written, carrying every sentence's support, so report.py decides from this file alone.
"""

import hashlib
import json
import re
import sys

NLI_MODEL = "MoritzLaurer/DeBERTa-v3-large-mnli-fever-anli-ling-wanli"
NLI_REVISION = "b3546ea6b0346eb6f8d5d68b13c7dc6d0376b3d7"
MAX_TOKENS = 512
WINDOW_TOKENS = 400

_BOUNDARY = re.compile(r"(?<=[.!?])\s+(?=[A-Z#\"'(])")
_MARKUP = re.compile(r"^\s*(?:[-*•]|\d+[.)])\s+")


def split_sentences(text):
    """Sentences of a summary: lines, then sentence ends; list markers and bold marks dropped."""
    out = []
    for line in text.replace("\r\n", "\n").split("\n"):
        line = _MARKUP.sub("", line.replace("**", "")).strip()
        if not line:
            continue
        for piece in _BOUNDARY.split(line):
            piece = piece.strip()
            if sum(ch.isalnum() for ch in piece) >= 3:
                out.append(piece)
    return out


def premise_of(lines):
    """The conversation block Spring AI's summary prompt carries (DialogueSummaryRunTest pins it)."""
    return "".join("User: " + line + "\n" for line in lines)


def windows(tokenizer, lines, hypothesis):
    """The premise whole when it fits beside the hypothesis, else overlapping windows of lines."""
    whole = premise_of(lines)
    budget = MAX_TOKENS - len(tokenizer(hypothesis)["input_ids"]) - 4
    if len(tokenizer(whole)["input_ids"]) <= budget:
        return [whole]
    size = min(WINDOW_TOKENS, budget)
    lengths = [len(tokenizer("User: " + l + "\n", add_special_tokens=False)["input_ids"]) for l in lines]
    out, start = [], 0
    while start < len(lines):
        end, used = start, 0
        while end < len(lines) and (used + lengths[end] <= size or end == start):
            used += lengths[end]
            end += 1
        out.append(premise_of(lines[start:end]))
        if end >= len(lines):
            break
        # Half a window of overlap, at least one line forward.
        back, kept = end, 0
        while back > start + 1 and kept + lengths[back - 1] <= size // 2:
            back -= 1
            kept += lengths[back]
        start = max(back, start + 1)
    return out


def main(items_path, arm, source, out_path):
    import torch
    from transformers import AutoModelForSequenceClassification, AutoTokenizer

    torch.manual_seed(0)
    tokenizer = AutoTokenizer.from_pretrained(NLI_MODEL, revision=NLI_REVISION)
    model = AutoModelForSequenceClassification.from_pretrained(NLI_MODEL, revision=NLI_REVISION)
    model.eval()
    entail = [i for i, label in model.config.id2label.items() if label.lower() == "entailment"]
    assert len(entail) == 1, model.config.id2label
    entail = entail[0]

    items = [json.loads(l) for l in open(items_path, encoding="utf-8") if l.strip()]
    if source == "gold":
        texts = {it["key"]: ("ok", it["reference"]) for it in items}
    elif source == "shuffled":
        texts = {it["key"]: ("ok", it["shuffled_reference"]) for it in items}
    else:
        texts = {}
        for l in open(source, encoding="utf-8"):
            if l.strip():
                row = json.loads(l)
                texts[row["key"]] = (row["status"], row.get("summary", ""))
                shown = premise_of(next(it for it in items if it["key"] == row["key"])["lines"])
                assert row["premiseSha256"] == hashlib.sha256(shown.encode()).hexdigest(), row["key"]

    done = set()
    try:
        for l in open(out_path, encoding="utf-8"):
            if l.strip():
                done.add(json.loads(l)["key"])
    except FileNotFoundError:
        pass

    with open(out_path, "a", encoding="utf-8") as out:
        for it in items:
            if it["key"] in done:
                continue
            status, text = texts.get(it["key"], ("missing", ""))
            row = {"key": it["key"], "dataset": it["dataset"], "arm": arm, "status": status}
            if status == "ok":
                sentences = split_sentences(text)
                support, windowed = [], False
                for sentence in sentences:
                    premises = windows(tokenizer, it["lines"], sentence)
                    windowed = windowed or len(premises) > 1
                    with torch.no_grad():
                        enc = tokenizer(
                            premises,
                            [sentence] * len(premises),
                            truncation="only_first",
                            max_length=MAX_TOKENS,
                            padding=True,
                            return_tensors="pt",
                        )
                        probs = torch.softmax(model(**enc).logits, dim=-1)[:, entail]
                    support.append(round(float(probs.max()), 6))
                row.update({"sentences": len(sentences), "support": support, "windowed": windowed})
                if arm not in ("gold", "shuffled"):
                    # A model's own output is kept; a dataset reference is not (its licence).
                    row["summary"] = text
                    row["sentenceText"] = sentences
            out.write(json.dumps(row, ensure_ascii=False) + "\n")
            out.flush()


if __name__ == "__main__":
    if len(sys.argv) != 5:
        sys.exit(__doc__)
    main(*sys.argv[1:])
