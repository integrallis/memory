#!/usr/bin/env python3
"""The leniency a vendor's judge carries, measured on our own answers (#75, G9).

mem0's published LongMemEval table is judged by one unified prompt for every question type that
tells the judge it "has a tendency to say no too quickly" and to "lean toward yes" when in doubt,
under gpt-5 (`memory-benchmarks` @ 4b61c5d, `benchmarks/longmemeval/prompts.py`, JUDGE_PROMPT;
`common/llm_client.py` `_parse_yes_no_judgment`: the last line that is exactly yes or no decides).
The benchmark's own judge (E112) is per question type under gpt-4o-2024-08-06. Nothing about a
number produced by one says anything about a number produced by the other until the same answers
have been judged by both. This script does that: it re-judges the committed hypotheses of an arm
(no new answers) under the vendor prompt, with the model named, and reports the delta per type.

    python3 vendor_judge.py build  --clone <memory-benchmarks clone>   # vendor_judge_prompts.json from source
    python3 vendor_judge.py check  --clone <clone>                      # the json matches the clone
    python3 vendor_judge.py rejudge --dataset <longmemeval_s_cleaned.json> --judged <judged_x.jsonl>... \
            --model openai:gpt-4o-2024-08-06 --out <dir> [--max-questions N]

The prompt text is extracted from the clone at build time and committed beside the harness with the
clone's commit and the text's sha256 (Apache-2.0 upstream; attribution in the json). `rejudge`
refuses a json whose sha does not match its own recorded text, and refuses a model that is not a
dated snapshot. No completion cap on any model: the prompt asks for a thinking block before the verdict line. A
gpt-5 family model is called without temperature (it rejects it) and that is recorded in the output.
"""

import argparse
import ast
import collections
import hashlib
import json
import os
import re
import subprocess
import sys
import time

import model_ids

HERE = os.path.dirname(os.path.abspath(__file__))
PROMPTS_JSON = os.path.join(HERE, "vendor_judge_prompts.json")
EXPECTED_COMMIT = "4b61c5d"


def sha256_text(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def extract_prompt(clone):
    """JUDGE_PROMPT as the module defines it, read by parsing the file, never by importing it."""
    path = os.path.join(clone, "benchmarks", "longmemeval", "prompts.py")
    tree = ast.parse(open(path, encoding="utf-8").read())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "JUDGE_PROMPT" for t in node.targets):
            return ast.literal_eval(node.value)
    raise SystemExit(f"JUDGE_PROMPT not found in {path}")


def clone_commit(clone):
    return subprocess.run(["git", "-C", clone, "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()


def build(clone):
    text = extract_prompt(clone)
    commit = clone_commit(clone)
    if not commit.startswith(EXPECTED_COMMIT):
        raise SystemExit(f"clone is at {commit}, expected {EXPECTED_COMMIT}: pin the clone before building")
    record = {
        "source": "mem0ai/memory-benchmarks benchmarks/longmemeval/prompts.py JUDGE_PROMPT (Apache-2.0)",
        "commit": commit, "sha256": sha256_text(text), "placeholders": sorted(set(re.findall(r"\{(\w+)\}", text))),
        "verdict_rule": "common/llm_client.py _parse_yes_no_judgment: after any </thinking> tag, the last non-empty line equal to 'yes' or 'no' decides; otherwise False",
        "judge_call": "temperature 0 (generate(system='', user=prompt, temperature=0)); the suite judged with gpt-5",
        "prompt": text,
    }
    with open(PROMPTS_JSON, "w", encoding="utf-8") as f:
        json.dump(record, f, indent=2)
    print(f"vendor_judge_prompts.json written: commit {commit}, sha256 {record['sha256'][:12]}, placeholders {record['placeholders']}")


def load_prompts():
    record = json.load(open(PROMPTS_JSON, encoding="utf-8"))
    if sha256_text(record["prompt"]) != record["sha256"]:
        raise SystemExit("vendor_judge_prompts.json: the prompt text does not match its recorded sha256")
    return record


def check(clone):
    record = load_prompts()
    live = extract_prompt(clone)
    commit = clone_commit(clone)
    same = sha256_text(live) == record["sha256"]
    print(f"json commit {record['commit']} sha {record['sha256'][:12]}; clone {commit} sha {sha256_text(live)[:12]}; {'match' if same else 'DIFFER'}")
    return 0 if same else 1


def parse_verdict(raw):
    text = (raw or "").strip()
    if not text:
        return False
    region = re.split(r"</judge_thinking>|</thinking>", text, flags=re.IGNORECASE)[-1].strip()
    for line in reversed([l.strip().lower() for l in region.splitlines() if l.strip()]):
        if line == "yes":
            return True
        if line == "no":
            return False
    return False


def rejudge(args):
    record = load_prompts()
    model = model_ids.ref(args.model, "--model")
    reasoning = model_ids.is_reasoning(model)
    data = {e["question_id"]: e for e in json.load(open(args.dataset, encoding="utf-8"))}
    client = model_ids.client(model, timeout=120, max_retries=0)
    os.makedirs(args.out, exist_ok=True)
    summary = {"model": model, "models": model_ids.provenance(), "prompt_sha256": record["sha256"], "prompt_commit": record["commit"],
               "deviation": "called without temperature (a reasoning model rejects it); no completion cap" if reasoning else "temperature 0, no completion cap (the prompt asks for a thinking block before the verdict)",
               "response_models": collections.Counter(), "retries": 0, "files": {}}
    for judged_path in args.judged:
        rows = [json.loads(l) for l in open(judged_path, encoding="utf-8") if l.strip()]
        if args.max_questions:
            rows = rows[: args.max_questions]
        out_path = os.path.join(args.out, "rejudged_" + model + "_" + os.path.basename(judged_path))
        per_type = collections.defaultdict(lambda: {"official": 0, "vendor": 0, "n": 0, "flipped_to_yes": 0, "flipped_to_no": 0})
        done = {}
        if args.resume and os.path.exists(out_path):
            # verdicts already written stand; the run continues where it stopped (a run killed by a
            # time limit is resumed, never re-judged, so the record keeps one verdict per answer)
            for line in open(out_path, encoding="utf-8"):
                if line.strip():
                    row = json.loads(line)
                    done[row["question_id"]] = row
            print(f"  {os.path.basename(judged_path)}: resuming after {len(done)} verdicts", flush=True)
        with open(out_path, "a" if args.resume else "w", encoding="utf-8") as f:
            for i, r in enumerate(rows):
                e = data[r["question_id"]]
                if r["question_id"] in done:
                    prev = done[r["question_id"]]
                    t = e["question_type"] + ("_abs" if "_abs" in r["question_id"] else "")
                    p = per_type[t]; p["n"] += 1; p["official"] += prev["official"]; p["vendor"] += prev["vendor"]
                    p["flipped_to_yes"] += (prev["vendor"] and not prev["official"]); p["flipped_to_no"] += (prev["official"] and not prev["vendor"])
                    continue
                prompt = record["prompt"].format(question=e["question"], answer=str(e["answer"]), response=r["hypothesis"], question_date=e.get("question_date", ""))
                for attempt in range(4):
                    try:
                        kwargs = {} if reasoning else {"temperature": 0}
                        response = client.chat.completions.create(model=model, messages=[{"role": "user", "content": prompt}], **kwargs)
                        break
                    except Exception as exc:  # noqa: BLE001
                        summary["retries"] += 1
                        if attempt == 3:
                            raise
                        time.sleep(2 ** attempt)
                summary["response_models"][getattr(response, "model", None) or "(unreported)"] += 1
                raw = response.choices[0].message.content or ""
                vendor = parse_verdict(raw)
                official = bool(r["autoeval_label"]["label"])
                t = e["question_type"] + ("_abs" if "_abs" in r["question_id"] else "")
                p = per_type[t]; p["n"] += 1; p["official"] += official; p["vendor"] += vendor
                p["flipped_to_yes"] += (vendor and not official); p["flipped_to_no"] += (official and not vendor)
                print(json.dumps({"question_id": r["question_id"], "question_type": e["question_type"], "official": official, "vendor": vendor, "vendor_raw": raw[-200:]}), file=f, flush=True)
                if (i + 1) % 25 == 0:
                    print(f"  {os.path.basename(judged_path)} {i + 1}/{len(rows)}", flush=True)
        n = sum(p["n"] for p in per_type.values())
        off = sum(p["official"] for p in per_type.values()); ven = sum(p["vendor"] for p in per_type.values())
        summary["files"][os.path.basename(judged_path)] = {
            "n": n, "official_accuracy": round(100 * off / n, 2), "vendor_accuracy": round(100 * ven / n, 2),
            "delta_points": round(100 * (ven - off) / n, 2),
            "flipped_to_yes": sum(p["flipped_to_yes"] for p in per_type.values()), "flipped_to_no": sum(p["flipped_to_no"] for p in per_type.values()),
            "per_type": {t: {**p, "official_acc": round(100 * p["official"] / p["n"], 1), "vendor_acc": round(100 * p["vendor"] / p["n"], 1)} for t, p in sorted(per_type.items())},
            "output": os.path.basename(out_path),
        }
        print(f"{os.path.basename(judged_path)}: official {summary['files'][os.path.basename(judged_path)]['official_accuracy']} -> vendor {summary['files'][os.path.basename(judged_path)]['vendor_accuracy']} ({summary['files'][os.path.basename(judged_path)]['delta_points']:+.2f})")
    summary["response_models"] = dict(summary["response_models"])
    with open(os.path.join(args.out, f"leniency_{model}.json"), "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=2)
    print(f"summary -> {os.path.join(args.out, f'leniency_{model}.json')}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build"); b.add_argument("--clone", required=True)
    c = sub.add_parser("check"); c.add_argument("--clone", required=True)
    r = sub.add_parser("rejudge"); r.add_argument("--dataset", required=True); r.add_argument("--judged", nargs="+", required=True)
    r.add_argument("--model", default=None, type=model_ids.option("--model"),
                   help="the judge: local:<id>, or hosted by opt-in as openai:<dated snapshot> (the benchmark's own judge is "
                        "openai:gpt-4o-2024-08-06); unset, $MEMORY_BENCH_LOCAL_MODEL or a refusal (#255)")
    r.add_argument("--out", required=True); r.add_argument("--max-questions", type=int, default=0)
    r.add_argument("--resume", action="store_true", help="keep the verdicts already in the output files and judge only the rest")
    args = ap.parse_args()
    if args.cmd == "rejudge":
        model_ids.resolve_args(args, model="--model")
    if args.cmd == "build":
        build(args.clone)
    elif args.cmd == "check":
        return check(args.clone)
    else:
        rejudge(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
