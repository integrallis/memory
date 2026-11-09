#!/usr/bin/env python3
"""Blind pairwise arena for two variants' outputs over the same inputs (#76, after Letta's
reflection arena): the only direct signal for a consolidation step, which none of LongMemEval,
LoCoMo or MemoryAgentBench scores.

Inputs are two jsonl files with one row per shared `id`: {"id": ..., "text": ...} (anything else is
carried into the log). For every id present in both, the two texts are shown as "1" and "2" in an
order drawn from a seeded generator, so the chooser cannot tell which variant is which; the choice
(1, 2 or tie) and the order are logged, and `tally` reads the log back into wins per variant with
the order revealed. The chooser is a person at the terminal (default) or a judge model named with
--judge (a dated snapshot; its prompt is in this file, so it is part of the record).

    python3 arena.py pair  A.jsonl B.jsonl --out pairs.jsonl --seed 7 [--context transcripts.jsonl]
    python3 arena.py run   pairs.jsonl --out choices.jsonl [--judge gpt-4o-2024-08-06]
    python3 arena.py tally choices.jsonl

The seed is written into every pair so a run is reproducible, and a pair log without a seed is
refused by `tally`.
"""

import argparse
import collections
import json
import random
import sys

import model_ids

JUDGE_PROMPT = (
    "You are comparing two candidate summaries of the same conversation, written by two systems.\n"
    "Judge only which one a reader would rather have as their memory of that conversation: more of\n"
    "what matters kept, less invented, less lost, better organised. Do not reward length.\n\n"
    "Conversation (may be truncated):\n{context}\n\n"
    "Candidate 1:\n{one}\n\nCandidate 2:\n{two}\n\n"
    "Answer with exactly one of: 1, 2, tie."
)


def read_jsonl(path):
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def pair(a_rows, b_rows, seed, context_by_id=None):
    """Pairs by shared id; a seeded coin per pair decides which variant is shown first."""
    a = {r["id"]: r for r in a_rows}
    b = {r["id"]: r for r in b_rows}
    shared = sorted(set(a) & set(b))
    rng = random.Random(seed)
    pairs = []
    for pid in shared:
        a_first = rng.random() < 0.5
        first, second = (("A", a[pid]), ("B", b[pid])) if a_first else (("B", b[pid]), ("A", a[pid]))
        pairs.append({
            "id": pid, "seed": seed,
            "shown_1": {"variant": first[0], "text": first[1]["text"]},
            "shown_2": {"variant": second[0], "text": second[1]["text"]},
            "context": (context_by_id or {}).get(pid, ""),
        })
    return pairs


def choose_human(p):
    print("=" * 78)
    if p.get("context"):
        print("CONTEXT:\n" + p["context"][:4000] + ("\n[...]" if len(p["context"]) > 4000 else ""))
    print("-" * 78 + "\nCANDIDATE 1:\n" + p["shown_1"]["text"] + "\n" + "-" * 78 + "\nCANDIDATE 2:\n" + p["shown_2"]["text"])
    while True:
        answer = input("Which should be kept as the memory? [1/2/tie] ").strip().lower()
        if answer in ("1", "2", "tie"):
            return answer, ""


def choose_model(p, model, client):
    prompt = JUDGE_PROMPT.format(context=p.get("context", "")[:12000], one=p["shown_1"]["text"], two=p["shown_2"]["text"])
    response = client.chat.completions.create(model=model, messages=[{"role": "user", "content": prompt}],
                                              temperature=0, max_tokens=4)
    text = (response.choices[0].message.content or "").strip().lower()
    choice = "tie" if "tie" in text else ("1" if text.startswith("1") else ("2" if text.startswith("2") else "tie"))
    return choice, text


def tally(choices):
    """Wins per variant with the blind order revealed; a row without a seed is refused."""
    wins = collections.Counter()
    for c in choices:
        if c.get("seed") is None:
            raise SystemExit(f"pair {c.get('id')} carries no seed; the run is not reproducible and is not tallied")
        if c["choice"] == "tie":
            wins["tie"] += 1
        else:
            wins[c[f"shown_{c['choice']}"]["variant"]] += 1
    return dict(wins)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    p1 = sub.add_parser("pair"); p1.add_argument("a"); p1.add_argument("b"); p1.add_argument("--out", required=True)
    p1.add_argument("--seed", type=int, required=True); p1.add_argument("--context", default=None)
    p2 = sub.add_parser("run"); p2.add_argument("pairs"); p2.add_argument("--out", required=True)
    p2.add_argument("--judge", default=None, type=model_ids.option("--judge"),
                    help="a model chooser, local:<id> or openai:<dated snapshot> (#255); unset, a human chooses")
    p3 = sub.add_parser("tally"); p3.add_argument("choices")
    args = ap.parse_args()
    if getattr(args, "judge", None) is not None:
        model_ids.resolve_args(args, judge="--judge")
    if args.cmd == "pair":
        ctx = {r["id"]: r["text"] for r in read_jsonl(args.context)} if args.context else None
        pairs = pair(read_jsonl(args.a), read_jsonl(args.b), args.seed, ctx)
        with open(args.out, "w", encoding="utf-8") as f:
            for p in pairs:
                f.write(json.dumps(p) + "\n")
        print(f"{len(pairs)} pairs, seed {args.seed} -> {args.out}")
    elif args.cmd == "run":
        pairs = read_jsonl(args.pairs)
        client = model = None
        if args.judge:
            model = args.judge
            client = model_ids.client(model)
        chooser = model_ids.provenance().get("judge") or "human"
        with open(args.out, "w", encoding="utf-8") as f:
            for p in pairs:
                choice, raw = choose_model(p, model, client) if model else choose_human(p)
                f.write(json.dumps({**p, "choice": choice, "chooser": model or "human", "chooser_model": chooser,
                                    "raw": raw}) + "\n")
        print(f"{len(pairs)} choices -> {args.out}")
    else:
        result = tally(read_jsonl(args.choices))
        print(json.dumps(result))
    return 0


if __name__ == "__main__":
    sys.exit(main())
