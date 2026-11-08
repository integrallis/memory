#!/usr/bin/env python3
"""C3 (#281) / C5 (#266): derive every reported number and both decisions from raw/.

    python3 summarize.py > results.md      tables and decisions
    python3 summarize.py --gate            the reproduction gate (needs tiktoken; exits 1 on failure)

An arm is read only if its log carries the OK banner and no FAILED banner. Every mean is over the
per-query rows in raw/<dataset>/<arm>__<channel>.tsv. Decision rules are the README's, applied
mechanically; a rule whose arms are missing reads "pending", never pass or fail.
"""
import csv
import json
import os
import re
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw")
Q184 = os.path.join(HERE, "..", "2026-11-05-embedder-quality-184", "raw", "gemma-300m", "none")
PROJECTS = os.environ.get("PROJECTS_DIR", os.path.abspath(os.path.join(HERE, "..", "..", "..")))
DERIVED = os.path.join(PROJECTS, "memory-datasets", "cache", "c3c5-2026-11-08")
BUDGETS = [1000, 4000, 13600]
CHANNELS = ["hybrid", "lexical-only"]
DECIDING = "hybrid"
ARMS = {
    "locomo": ["raw", "only:observation", "fused:observation", "expand:observation",
               "merge:observation", "only:summary", "fused:summary", "expand:summary"],
    "longmemeval-s": ["raw", "only:userfact", "fused:userfact", "expand:userfact", "merge:userfact"],
    "mab-cr": ["raw", "only:statement", "fused:statement", "expand:statement"],
}
LOCOMO_CATEGORIES = {"1": "multi-hop", "2": "temporal", "3": "open-domain", "4": "single-hop"}
OK = re.compile(r"^=== .* OK: ", re.M)


def ok(log):
    if not os.path.exists(log):
        return False
    text = open(log, encoding="utf-8", errors="replace").read()
    return bool(OK.search(text)) and "ARM FAILED" not in text


def load(dataset, arm, channel):
    file = arm.replace(":", "-")
    if not ok(os.path.join(RAW, dataset, file + ".log")):
        return None
    path = os.path.join(RAW, dataset, f"{file}__{channel}.tsv")
    with open(path, encoding="utf-8") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def stats(rows):
    """Means over the rows; coverage over rows with gold, containment over all."""
    gold_rows = [r for r in rows if int(r["gold"]) > 0]
    out = {"n": len(rows), "n_gold": len(gold_rows)}
    for b in BUDGETS:
        out[f"cov{b}"] = (sum(int(r[f"covered@{b}"]) / int(r["gold"]) for r in gold_rows) / len(gold_rows)
                          if gold_rows else None)
        out[f"con{b}"] = sum(int(r[f"contained@{b}"]) for r in rows) / len(rows)
        out[f"tok{b}"] = sum(int(r[f"tokens@{b}"]) for r in rows) / len(rows)
        out[f"exh{b}"] = sum(int(r[f"exhausted@{b}"]) for r in rows)
    for k in (5, 10):
        out[f"covk{k}"] = (sum(int(r[f"covered@k{k}"]) / int(r["gold"]) for r in gold_rows) / len(gold_rows)
                           if gold_rows else None)
        out[f"tokk{k}"] = sum(int(r[f"tokens@k{k}"]) for r in rows) / len(rows)
        out[f"conk{k}"] = sum(int(r[f"contained@k{k}"]) for r in rows) / len(rows)
    out["mrr10"] = (sum(float(r["rr@k10"]) for r in gold_rows) / len(gold_rows)) if gold_rows else None
    return out


def f3(x):
    return "—" if x is None else f"{x:.3f}"


def qeq(delta, n):
    return "—" if delta is None else f"{delta * n:+.1f}"


def table(dataset, data):
    lines = []
    has_gold = dataset != "mab-cr"
    for channel in CHANNELS:
        base = data.get(("raw", channel))
        lines.append(f"\n**{dataset}, {channel}**" + (" (decision line)" if channel == DECIDING else ""))
        head = "| arm | n |"
        rule = "|---|---:|"
        for b in BUDGETS:
            if has_gold:
                head += f" cov@{b} | Δq |"
                rule += "---:|---:|"
            head += f" con@{b} | Δq |"
            rule += "---:|---:|"
        if has_gold:
            head += " cov@k10 | tok@k10 | MRR@10 |"
            rule += "---:|---:|---:|"
        else:
            head += " con@k10 | tok@k10 |"
            rule += "---:|---:|"
        lines += ["", head, rule]
        for arm in ARMS[dataset]:
            s = data.get((arm, channel))
            if s is None:
                lines.append(f"| {arm} | not run |" + " |" * (head.count("|") - 3))
                continue
            row = f"| {arm} | {s['n']} |"
            for b in BUDGETS:
                if has_gold:
                    d = None if base is None or arm == "raw" else s[f"cov{b}"] - base[f"cov{b}"]
                    row += f" {f3(s[f'cov{b}'])} | {qeq(d, s['n_gold'])} |"
                d = None if base is None or arm == "raw" else s[f"con{b}"] - base[f"con{b}"]
                row += f" {f3(s[f'con{b}'])} | {qeq(d, s['n'])} |"
            if has_gold:
                row += f" {f3(s['covk10'])} | {s['tokk10']:.0f} | {f3(s['mrr10'])} |"
            else:
                row += f" {f3(s['conk10'])} | {s['tokk10']:.0f} |"
            lines.append(row)
        # Budget actually used and rankings that ran out, so a saturated cell reads as one.
        lines += ["", "Mean tokens served at each budget, and queries whose ranking ran out first:", "",
                  "| arm | " + " | ".join(f"tok@{b} | out@{b}" for b in BUDGETS) + " |",
                  "|---|" + "---:|---:|" * len(BUDGETS)]
        for arm in ARMS[dataset]:
            s = data.get((arm, channel))
            if s is not None:
                lines.append(f"| {arm} | " + " | ".join(f"{s[f'tok{b}']:.0f} | {s[f'exh{b}']}" for b in BUDGETS) + " |")
    return lines


def by_category(rows, key):
    groups = defaultdict(list)
    for r in rows:
        groups[r[key]].append(r)
    return groups


def category_table(dataset, raw_rows, arm_rows_by_arm, names):
    lines = [f"\n**{dataset}, per category, {DECIDING}: Δ vs raw in question-equivalents (coverage / containment)**", ""]
    cats = sorted(by_category(raw_rows, "category"))
    head = "| arm | budget | " + " | ".join(f"{names.get(c, c)} (n={len(by_category(raw_rows, 'category')[c])})" for c in cats) + " |"
    lines += [head, "|---|---:|" + "---|" * len(cats)]
    raw_cat = {c: stats(rs) for c, rs in by_category(raw_rows, "category").items()}
    for arm, rows in arm_rows_by_arm.items():
        cat = {c: stats(rs) for c, rs in by_category(rows, "category").items()}
        for b in BUDGETS:
            cells = []
            for c in cats:
                a, r = cat[c], raw_cat[c]
                dc = None if a[f"cov{b}"] is None else a[f"cov{b}"] - r[f"cov{b}"]
                cells.append(f"{qeq(dc, a['n_gold'])} / {qeq(a[f'con{b}'] - r[f'con{b}'], a['n'])}")
            lines.append(f"| {arm} | {b} | " + " | ".join(cells) + " |")
    return lines


def c3_decision(rows):
    """README rule C3, LoCoMo, hybrid. Returns (lines, verdict)."""
    raw = rows.get("raw")
    units = [a for a in ARMS["locomo"] if a != "raw"]
    missing = [a for a in ["raw"] + units if rows.get(a) is None]
    if missing:
        return [f"C3: pending, arms not run: {', '.join(missing)}"], "pending"
    lines, advancing = [], []
    raw_all = stats(raw)
    raw_cat = {c: stats(rs) for c, rs in by_category(raw, "category").items()}
    for unit in units:
        s_all = stats(rows[unit])
        cat = {c: stats(rs) for c, rs in by_category(rows[unit], "category").items()}
        for b in BUDGETS:
            n = s_all["n_gold"]
            d_all = (s_all[f"cov{b}"] - raw_all[f"cov{b}"]) * n
            d_cats = {c: (cat[c][f"cov{b}"] - raw_cat[c][f"cov{b}"]) * cat[c]["n_gold"] for c in cat}
            con = (s_all[f"con{b}"] - raw_all[f"con{b}"]) * s_all["n"]
            i = d_all > 2
            ii = any(v > 2 for v in d_cats.values())
            iii = all(v >= -2 for v in d_cats.values())
            iv = (not unit.startswith(("only:", "fused:"))) or con >= -2
            passed = i and ii and iii and iv
            if passed:
                advancing.append(f"{unit}@{b}")
            lines.append(f"- {unit} @ {b}: coverage {d_all:+.1f} q-eq overall (i {'yes' if i else 'no'}); "
                         f"categories {', '.join(f'{LOCOMO_CATEGORIES[c]} {v:+.1f}' for c, v in sorted(d_cats.items()))} "
                         f"(ii {'yes' if ii else 'no'}, iii {'yes' if iii else 'no'}); containment {con:+.1f} q-eq "
                         f"(iv {'yes' if iv else 'no'}) -> {'ADVANCES' if passed else 'does not advance'}")
    verdict = ("advance: " + ", ".join(advancing)) if advancing else (
        "KILL: no unit beats raw turns at any budget; recorded null "
        "\"published consolidation does not improve retrieval under our pipeline\"")
    return lines, verdict


def c5_decision(loaded):
    """README rule C5 on LoCoMo (observation) and LongMemEval-S (userfact), hybrid."""
    legs = {"locomo": "observation", "longmemeval-s": "userfact"}
    need = [(d, a) for d, f in legs.items() for a in ("raw", f"only:{f}", f"fused:{f}", f"merge:{f}", f"expand:{f}")]
    missing = [f"{d} {a}" for d, a in need if loaded.get((d, a, DECIDING)) is None]
    if missing:
        return [f"C5: pending, arms not run: {', '.join(missing)}"], "pending"
    st = {(d, a): stats(loaded[(d, a, DECIDING)]) for d, a in need}
    lines, advancing = [], []
    for kind in ("fused", "merge", "expand"):
        wins = {}
        for d, f in legs.items():
            s, raw, only = st[(d, f"{kind}:{f}")], st[(d, "raw")], st[(d, f"only:{f}")]
            per_budget = []
            for b in (4000, 13600):
                over_raw = (s[f"con{b}"] - raw[f"con{b}"]) * s["n"]
                over_only = (s[f"con{b}"] - only[f"con{b}"]) * s["n"]
                cov = (s[f"cov{b}"] - raw[f"cov{b}"]) * s["n_gold"]
                won = over_raw > 2 and over_only > 2 and cov >= -2
                per_budget.append((b, won))
                lines.append(f"- {kind}:{f} on {d} @ {b}: containment {over_raw:+.1f} q-eq over raw, "
                             f"{over_only:+.1f} over facts-only; coverage {cov:+.1f} over raw -> "
                             f"{'beats both' if won else 'does not'}")
            wins[d] = {b for b, w in per_budget if w}
        common = wins["locomo"] & wins["longmemeval-s"]
        if common:
            advancing.append(f"{kind} @ {sorted(common)}")
    merge_beats = {}
    for d, f in legs.items():
        merge_beats[d] = any((st[(d, f"merge:{f}")][f"con{b}"] - st[(d, "raw")][f"con{b}"]) * st[(d, "raw")]["n"] > 2
                             for b in (4000, 13600))
    value_loses = all((st[(d, f"only:{f}")][f"con{b}"] - st[(d, "raw")][f"con{b}"]) * st[(d, "raw")]["n"] < -2
                      for d, f in legs.items() for b in (4000, 13600))
    verdict = []
    verdict.append(("advance to the judged arms: " + "; ".join(advancing)) if advancing
                   else "no arm beats both raw turns and facts-only on both datasets: none advances")
    if not any(merge_beats.values()):
        verdict.append("KILL: merge (K = turn + facts) beats raw on neither dataset; LongMemEval's key-expansion "
                       "result is recorded as not transferring")
    else:
        verdict.append("merge beats raw on: " + ", ".join(d for d, v in merge_beats.items() if v))
    verdict.append("facts as the served value lose on both datasets at both budgets: "
                   + ("confirmed" if value_loses else "not confirmed"))
    return lines, " | ".join(verdict)


def gate():
    failures = []

    def check(cond, msg):
        print(("ok   " if cond else "FAIL ") + msg)
        if not cond:
            failures.append(msg)

    prep = os.path.join(RAW, "prepare.log")
    check(ok(prep), "raw/prepare.log has its OK banner")
    if ok(prep):
        text = open(prep, encoding="utf-8").read()
        counts = [json.loads(m) for m in re.findall(r"^counts (\{.*\})$", text, re.M)]
        lo, lme, mab = counts[0], counts[1], counts[2]
        check(lo["turns"] == 5882, f"LoCoMo turns 5,882 (E113, E119): {lo['turns']}")
        check(lo["gold_turn_union"] == 1430, f"LoCoMo gold-turn union 1,430 (E119): {lo['gold_turn_union']}")
        check(lo["questions"] == 1986 and lo["excluded_category5"] == 446,
              f"LoCoMo 1,986 questions, 446 adversarial (E113): {lo['questions']}, {lo['excluded_category5']}")
        check(lme["scored"] == 119, f"LongMemEval-S questions 0-124 scored 119 (E111, #184): {lme['scored']}")
        check(mab["questions"] == 800, f"MemoryAgentBench FC 8 x 100 questions (E110): {mab['questions']}")
    log = os.path.join(RAW, "gate", "longmemeval-s-raw-k5.log")
    check(ok(log), "raw/gate/longmemeval-s-raw-k5.log has its OK banner")
    if ok(log):
        text = open(log, encoding="utf-8").read()
        m = re.search(r"Embedding cache .*: (\d+) of (\d+) distinct texts cached, (\d+) to embed", text)
        check(m is not None and m.group(3) == "0", f"every gate text came from #184's cache: {m and m.group(0)}")
        reference = defaultdict(dict)
        for shard in (0, 75, 90):
            with open(os.path.join(Q184, f"longmemeval-{shard}.tsv"), encoding="utf-8") as f:
                for row in csv.DictReader(f, delimiter="\t"):
                    reference[row["configuration"]][row["query"]] = row
        fields = ["relevant", "found", "recall", "reciprocalRank", "returned"]
        for channel in CHANNELS:
            with open(os.path.join(RAW, "gate", f"reproduce-{channel}.tsv"), encoding="utf-8") as f:
                rows = list(csv.DictReader(f, delimiter="\t"))
            ref = reference[channel]
            same = sum(1 for r in rows if r["query"] in ref and all(r[x] == ref[r["query"]][x] for x in fields))
            recall = sum(float(r["recall"]) for r in rows) / len(rows)
            mrr = sum(float(r["reciprocalRank"]) for r in rows) / len(rows)
            check(len(rows) == len(ref) == 119 and same == 119,
                  f"{channel} k=5: {same} of {len(rows)} per-query rows identical to #184's gemma-300m rows "
                  f"(recall@5 {recall:.3f}, MRR {mrr:.3f})")
        try:
            import tiktoken
            encoding = tiktoken.get_encoding("o200k_base")
            texts = {}
            with open(os.path.join(DERIVED, "longmemeval-s.jsonl"), encoding="utf-8") as f:
                for line, _ in zip(f, range(2)):
                    h = json.loads(line)
                    for t in h["turns"]:
                        texts[(h["id"], t["id"])] = t["text"]
                    for fam in h["derivatives"].values():
                        for d in fam:
                            texts[(h["id"], d["id"])] = d["text"]
            with open(os.path.join(RAW, "gate", "token-check.tsv"), encoding="utf-8") as f:
                rows = list(csv.DictReader(f, delimiter="\t"))
            agree = sum(1 for r in rows if len(encoding.encode_ordinary(texts[(r["haystack"], r["unit"])])) == int(r["tokens"]))
            check(agree == len(rows) and rows, f"jtokkit o200k_base counts equal tiktoken's on {agree} of {len(rows)} texts")
        except ImportError:
            check(False, "tiktoken is needed for the tokenizer cross-check (memory-datasets/venv-mab)")
    if failures:
        print(f"GATE FAILED: {len(failures)} check(s)")
        sys.exit(1)
    print("GATE PASSED")


def main():
    if "--gate" in sys.argv:
        gate()
        return
    out = ["# C3 / C5 results (generated by summarize.py from raw/; do not edit)", ""]
    out.append("cov@B = mean share of a question's gold turns inside the context served at a budget of B "
               "o200k tokens (a derivative is credited with the turns it cites); con@B = share of questions "
               "whose normalised answer string is inside that context; Δq = difference from raw turns in "
               "question-equivalents (Δ mean × n). The noise bar is 2 question-equivalents. cov@k10 / tok@k10 = "
               "the same at the first 10 records with no budget, and the tokens those records served.")
    loaded = {}
    for dataset in ARMS:
        data = {}
        for arm in ARMS[dataset]:
            for channel in CHANNELS:
                rows = load(dataset, arm, channel)
                if rows is not None:
                    loaded[(dataset, arm, channel)] = rows
                    data[(arm, channel)] = stats(rows)
        out.append(f"\n## {dataset}")
        out += table(dataset, data)
        raw_rows = loaded.get((dataset, "raw", DECIDING))
        if raw_rows and dataset != "mab-cr":
            others = {a: loaded[(dataset, a, DECIDING)] for a in ARMS[dataset][1:] if (dataset, a, DECIDING) in loaded}
            if others:
                names = LOCOMO_CATEGORIES if dataset == "locomo" else {}
                out += category_table(dataset, raw_rows, others, names)
        if raw_rows and dataset == "mab-cr":
            others = {a: loaded[(dataset, a, DECIDING)] for a in ARMS[dataset][1:] if (dataset, a, DECIDING) in loaded}
            if others:
                out.append(f"\n**mab-cr, per sample, {DECIDING}: containment by budget**\n")
                samples = sorted(by_category(raw_rows, "category"))
                out.append("| arm | " + " | ".join(f"{s.replace('factconsolidation_', '')} @{b}" for s in samples for b in BUDGETS) + " |")
                out.append("|---|" + "---:|" * (len(samples) * len(BUDGETS)))
                for arm, rows in {"raw": raw_rows, **others}.items():
                    cat = {c: stats(rs) for c, rs in by_category(rows, "category").items()}
                    out.append(f"| {arm} | " + " | ".join(f3(cat[s][f'con{b}']) for s in samples for b in BUDGETS) + " |")
    out.append("\n## Decisions (README rules, applied by this script)\n")
    c3_rows = {a: loaded.get(("locomo", a, DECIDING)) for a in ARMS["locomo"]}
    lines, verdict = c3_decision(c3_rows)
    out.append("### C3 (#281)\n")
    out += lines
    out.append(f"\n**C3 verdict: {verdict}**\n")
    lines, verdict = c5_decision(loaded)
    out.append("### C5 (#266)\n")
    out += lines
    out.append(f"\n**C5 verdict: {verdict}**")
    print("\n".join(out))


if __name__ == "__main__":
    main()
