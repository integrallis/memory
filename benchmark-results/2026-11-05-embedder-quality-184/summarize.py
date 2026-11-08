#!/usr/bin/env python3
"""#184 section 4.1: derive every reported number from the raw run outputs.

    python3 summarize.py > results.md     the tables
    python3 summarize.py --gate           the reproduction gate only; exit status 0 iff it passed

Reads raw/<model>/<prefixes>/hotpotqa.{log,tsv} and raw/<model>/<prefixes>/longmemeval-<offset>.
{log,tsv}. A run whose log lacks its OK banner, or carries the FAILED banner, is refused and
reported incomplete. Means are exact, over every scored query's row; the LongMemEval W0.1-method
merge of rounded per-shard means is printed for the gate only.
"""
import csv
import math
import os
import re
import sys
from collections import defaultdict
from fractions import Fraction

HERE = os.path.dirname(os.path.abspath(__file__))
S3 = os.path.join(HERE, "..", "2026-11-04-local-rerank-s3", "raw")
A1_OFF = os.path.join(S3, "a1-hotpotqa", "off")             # .log / .tsv
S3_OFF = os.path.join(S3, "off")                            # shard-<offset>.log / .tsv
SHARDS = [(0, 75), (75, 15), (90, 35)]
BASELINE = ("gemma-300m", "none")
DATASETS = ["longmemeval", "hotpotqa"]
CONFIGS = ["semantic-only", "lexical-only", "hybrid"]
LINE = re.compile(r"^\s+(semantic-only|lexical-only|hybrid|rrfK=\d+)\s+([0-9.]+)\s+([0-9.]+)\s")

# The #184 tier targets (issue body, section 2), on the hybrid line. A target is met when the exact
# mean over the scored queries is at least the threshold.
TIERS = {
    "default": {"longmemeval": (0.757, 0.753), "hotpotqa": (0.903, 0.926)},
    "quality": {"longmemeval": (0.792, None), "hotpotqa": (0.923, None)},
    "fast": {"longmemeval": (0.674, None)},  # HotpotQA is report-only for the fast tier
}
NOISE = {"longmemeval": 0.017, "hotpotqa": 0.010}  # two questions' worth (issue section 2)


def read(path):
    return open(path, encoding="utf-8", errors="replace").read()


def config_lines(text):
    return [(m.group(1), m.group(2), m.group(3)) for m in map(LINE.match, text.splitlines()) if m]


def tsv_rows(path):
    with open(path, encoding="utf-8") as f:
        return list(csv.DictReader(f, delimiter="\t"))


def ok(text):
    return "ARM FAILED" not in text and re.search(r"^=== .* OK: ", text, re.M) is not None


def run_facts(text):
    n = int(re.search(r"— (\d+) queries, \d+ candidate documents", text).group(1))
    cache = re.search(r"Embedding cache .*: (\d+) of (\d+) distinct texts cached, (\d+) to embed", text)
    embedded = re.search(r"Embedded (\d+) texts in (\d+)s \((\d+) reused from cache\)", text)
    truncated = re.search(r"^(\d+) texts exceeded the model's context window", text, re.M)
    prefixes = re.search(r"^Embedding prefixes: (.*)$", text, re.M)
    embedder = re.search(r"^Embedder: (.*)$", text, re.M)
    return {
        "queries": n, "distinct": int(cache.group(2)), "missed": int(cache.group(3)),
        "seconds": int(embedded.group(2)), "truncated": int(truncated.group(1)) if truncated else 0,
        "prefixes": prefixes.group(1) if prefixes else "(not printed)",
        "embedder": embedder.group(1), "lines": config_lines(text),
    }


def load(model, prefixes, dataset):
    """(data, None) or (None, reason). data: rows per configuration, plus per-file facts."""
    base = os.path.join(HERE, "raw", model, prefixes)
    files = [("hotpotqa", None)] if dataset == "hotpotqa" else [(f"longmemeval-{o}", o) for o, _ in SHARDS]
    rows, facts = defaultdict(list), []
    for stem, _ in files:
        log, tsv = os.path.join(base, stem + ".log"), os.path.join(base, stem + ".tsv")
        if not os.path.exists(log):
            return None, "not run"
        text = read(log)
        if not ok(text):
            return None, f"raw/{model}/{prefixes}/{stem}.log has no OK banner"
        f = run_facts(text)
        per = defaultdict(int)
        for r in tsv_rows(tsv):
            rows[r["configuration"]].append(r)
            per[r["configuration"]] += 1
        bad = [c for c, k in per.items() if k != f["queries"]]
        if bad:
            return None, f"raw/{model}/{prefixes}/{stem}.tsv row count differs from the log for {bad}"
        facts.append(f)
    return {"rows": rows, "facts": facts}, None


def means(rows):
    n = len(rows)
    return sum(float(r["recall"]) for r in rows) / n, sum(float(r["reciprocalRank"]) for r in rows) / n


def exact_means(rows):
    """Recall and MRR means as exact fractions of the per-query values as written."""
    n = len(rows)
    return (sum(Fraction(r["recall"]) for r in rows) / n,
            sum(Fraction(r["reciprocalRank"]) for r in rows) / n)


def half_up(x, places=3):
    """Round an exact fraction half-up, as java.util.Formatter does for %.3f."""
    scaled = math.floor(x * 10 ** places + Fraction(1, 2))  # exact; x is non-negative
    return f"{scaled // 10 ** places}.{scaled % 10 ** places:0{places}d}"


def outcome(r):
    return (r["query"], r["found"], r["recall"], r["reciprocalRank"], r["returned"])


def rounded_merge(facts, cfg):
    total = sum(f["queries"] for f in facts)
    rs = ms = 0.0
    for f in facts:
        line = next(l for l in f["lines"] if l[0] == cfg)
        rs += float(line[1]) * f["queries"]
        ms += float(line[2]) * f["queries"]
    return f"{rs / total:.3f}", f"{ms / total:.3f}"


def gate(out):
    """The reproduction gate (protocol): prints its table, returns True iff every check passed."""
    passed = True
    out.append("## Reproduction gate\n")
    out.append("| check | expected | measured | pass |")
    out.append("|---|---|---|---|")

    def check(name, expected, measured):
        nonlocal passed
        same = expected == measured
        passed &= same
        out.append(f"| {name} | {expected} | {measured} | {'yes' if same else 'NO'} |")

    hot, err = load(*BASELINE, "hotpotqa")
    if err:
        check("gemma-300m HotpotQA 200 run", "OK", err)
    else:
        a1 = read(A1_OFF + ".log")
        check("gemma-300m HotpotQA: every configuration line equals S3 A1 `off`",
              str(config_lines(a1)), str(hot["facts"][0]["lines"]))
        theirs = [outcome(r) for r in tsv_rows(A1_OFF + ".tsv")]
        ours = [outcome(r) for r in tsv_rows(os.path.join(HERE, "raw", *BASELINE, "hotpotqa.tsv"))]
        check("gemma-300m HotpotQA: per-query rows equal S3 A1 `off` (all configurations)",
              "identical", "identical" if theirs == ours else "differ")
        check("gemma-300m HotpotQA: texts embedded (all from cache)", 0, hot["facts"][0]["missed"])
        # Amendment 2026-11-07: exact means as fractions, rounded half-up as the harness's Java
        # printf does. Python's float formatting rounds the exact mean 73/80 = 0.9125 to "0.912",
        # which made this check fail on per-query rows identical to S3 A1's.
        a1_rows = defaultdict(list)
        for r in tsv_rows(A1_OFF + ".tsv"):
            a1_rows[r["configuration"]].append(r)
        for cfg, printed in (("hybrid", "0.913 / 0.936"), ("lexical-only", "0.813 / 0.883")):
            ex, theirs_ex = exact_means(hot["rows"][cfg]), exact_means(a1_rows[cfg])
            check(f"gemma-300m HotpotQA {cfg} exact R@5 / MRR equal S3 A1 `off`",
                  " / ".join(map(str, theirs_ex)), " / ".join(map(str, ex)))
            check(f"gemma-300m HotpotQA {cfg} R@5 / MRR, half-up to 3 places (S3 A1 `off` log)",
                  printed, " / ".join(half_up(x) for x in ex))

    lme, err = load(*BASELINE, "longmemeval")
    if err:
        check("gemma-300m LongMemEval-S run", "OK", err)
    else:
        for (offset, _), f in zip(SHARDS, lme["facts"]):
            check(f"gemma-300m LongMemEval-S shard {offset}: configuration lines equal S3 `off`",
                  str(config_lines(read(os.path.join(S3_OFF, f"shard-{offset}.log")))), str(f["lines"]))
            theirs = [outcome(r) for r in tsv_rows(os.path.join(S3_OFF, f"shard-{offset}.tsv"))]
            ours = [outcome(r) for r in tsv_rows(os.path.join(HERE, "raw", *BASELINE, f"longmemeval-{offset}.tsv"))]
            check(f"gemma-300m LongMemEval-S shard {offset}: per-query rows equal S3 `off`",
                  "identical", "identical" if theirs == ours else "differ")
        check("gemma-300m LongMemEval-S: texts embedded (all from cache)", 0,
              sum(f["missed"] for f in lme["facts"]))
        check("LongMemEval-S hybrid, W0.1 merge of rounded shard means", "0.774 / 0.771",
              " / ".join(rounded_merge(lme["facts"], "hybrid")))
        check("LongMemEval-S lexical-only, W0.1 merge of rounded shard means", "0.623 / 0.642",
              " / ".join(rounded_merge(lme["facts"], "lexical-only")))
    out.append(f"\n**Gate: {'PASSED' if passed else 'FAILED'}.**\n")
    return passed


def arms():
    root = os.path.join(HERE, "raw")
    found = []
    for model in sorted(os.listdir(root)) if os.path.isdir(root) else []:
        if not os.path.isdir(os.path.join(root, model)):
            continue  # e.g. raw/gate-first-run.out
        for prefixes in sorted(os.listdir(os.path.join(root, model))):
            if os.path.isdir(os.path.join(root, model, prefixes)):
                found.append((model, prefixes))
    found.sort(key=lambda a: (a != BASELINE, a))
    return found


def truncation(facts):
    """The harness counts truncation only for texts it embeds in that run, never for cache hits."""
    embedded = sum(x["missed"] for x in facts)
    if embedded == 0:
        return "not counted (all from cache)"
    return f"{sum(x['truncated'] for x in facts)} of {embedded} embedded this run"


def fmt(x):
    return "—" if x is None else f"{x:.4f}"


def main():
    out = ["# #184 section 4.1 results (generated by summarize.py from raw/; do not edit by hand)\n"]
    passed = gate(out)
    if "--gate" in sys.argv:
        print("\n".join(out))
        sys.exit(0 if passed else 1)
    if not passed:
        out.append("The gate did not pass; no candidate result below is interpreted.\n")

    data = {}
    for arm in arms():
        for ds in DATASETS:
            d, err = load(*arm, ds)
            data[arm + (ds,)] = (d, err)
    base = {ds: data.get(BASELINE + (ds,), (None, None))[0] for ds in DATASETS}

    # Lexical invariance per arm: the lexical channel never sees the embedder or a prefix.
    lexical_ok = {}
    out.append("## Lexical-only invariance (per-query rows against gemma-300m)\n")
    out.append("| model | prefixes | dataset | lexical rows identical to gemma-300m |")
    out.append("|---|---|---|---|")
    for (model, prefixes, ds), (d, err) in data.items():
        if d is None or base[ds] is None:
            continue
        same = [outcome(r) for r in d["rows"]["lexical-only"]] == [outcome(r) for r in base[ds]["rows"]["lexical-only"]]
        lexical_ok[(model, prefixes, ds)] = same
        out.append(f"| {model} | {prefixes} | {ds} | {'yes' if same else 'NO — not interpreted'} |")
    out.append("")

    out.append("## Results (exact means over scored queries; k=5, no rerank)\n")
    out.append("| model | prefixes | dataset | queries | semantic R@5 / MRR | lexical R@5 / MRR | hybrid R@5 / MRR "
               "| Δ hybrid R@5 / MRR vs gemma-300m | Δ semantic R@5 vs gemma-300m | hybrid better / worse / same "
               "| texts embedded this run / distinct (summed over shards) | truncated to fit | embed wall s (planning) |")
    out.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    hybrid = {}
    for (model, prefixes, ds), (d, err) in data.items():
        if d is None:
            if err != "not run":
                out.append(f"| {model} | {prefixes} | {ds} | INCOMPLETE: {err} | | | | | | | | | |")
            continue
        if not lexical_ok.get((model, prefixes, ds), False) or not passed:
            out.append(f"| {model} | {prefixes} | {ds} | not interpreted (gate or lexical check failed) | | | | | | | | | |")
            continue
        m = {c: means(d["rows"][c]) for c in CONFIGS}
        hybrid[(model, prefixes, ds)] = m["hybrid"]
        b = base[ds]
        bm = {c: means(b["rows"][c]) for c in CONFIGS}
        bq = {r["query"]: float(r["recall"]) for r in b["rows"]["hybrid"]}
        better = sum(1 for r in d["rows"]["hybrid"] if float(r["recall"]) > bq[r["query"]])
        worse = sum(1 for r in d["rows"]["hybrid"] if float(r["recall"]) < bq[r["query"]])
        n = len(d["rows"]["hybrid"])
        f = d["facts"]
        out.append(
            f"| {model} | {prefixes} | {ds} | {n} | {fmt(m['semantic-only'][0])} / {fmt(m['semantic-only'][1])} "
            f"| {fmt(m['lexical-only'][0])} / {fmt(m['lexical-only'][1])} | {fmt(m['hybrid'][0])} / {fmt(m['hybrid'][1])} "
            f"| {m['hybrid'][0] - bm['hybrid'][0]:+.4f} / {m['hybrid'][1] - bm['hybrid'][1]:+.4f} "
            f"| {m['semantic-only'][0] - bm['semantic-only'][0]:+.4f} | {better} / {worse} / {n - better - worse} "
            f"| {sum(x['missed'] for x in f)} / {sum(x['distinct'] for x in f)} | {truncation(f)} "
            f"| {sum(x['seconds'] for x in f)} |")
    out.append("")
    out.append("Embedding prefixes as each run printed them:\n")
    for (model, prefixes, ds), (d, _) in data.items():
        if d is not None:
            out.append(f"- {model} / {ds}: `{d['facts'][0]['prefixes']}`")
    out.append("")

    out.append("## Tier targets (#184 section 2, hybrid line)\n")
    out.append("Thresholds: default LongMemEval-S ≥ 0.757 / ≥ 0.753 and HotpotQA ≥ 0.903 / ≥ 0.926; quality "
               "LongMemEval-S ≥ 0.792 and HotpotQA ≥ 0.923 (recall@5); fast LongMemEval-S ≥ 0.674 (HotpotQA "
               "report-only). A tier needing a dataset that was not measured is `not measured`, not a fail.\n")
    out.append("| model | prefixes | LongMemEval-S hybrid | HotpotQA hybrid | default tier | quality tier | fast tier |")
    out.append("|---|---|---|---|---|---|---|")
    for model, prefixes in arms():
        if (model, prefixes) == BASELINE:
            continue
        verdict = {}
        for tier, need in TIERS.items():
            res = []
            for ds, (r_min, m_min) in need.items():
                h = hybrid.get((model, prefixes, ds))
                if h is None:
                    res.append(None)
                else:
                    # Exact: the tier decision never depends on float rounding.
                    ex = exact_means(data[(model, prefixes, ds)][0]["rows"]["hybrid"])
                    res.append(ex[0] >= Fraction(str(r_min))
                               and (m_min is None or ex[1] >= Fraction(str(m_min))))
            verdict[tier] = "FAIL" if False in res else ("not measured" if None in res else "pass")
        cell = lambda ds: (lambda h: "—" if h is None else f"{h[0]:.4f} / {h[1]:.4f}")(hybrid.get((model, prefixes, ds)))
        out.append(f"| {model} | {prefixes} | {cell('longmemeval')} | {cell('hotpotqa')} "
                   f"| {verdict['default']} | {verdict['quality']} | {verdict['fast']} |")
    out.append("")

    out.append("## Prefix variants (same model, prefixed against raw text)\n")
    out.append("| model | prefixes | dataset | Δ hybrid R@5 / MRR | Δ semantic R@5 / MRR | beyond noise (two questions) |")
    out.append("|---|---|---|---|---|---|")
    for (model, prefixes, ds), (d, _) in data.items():
        if prefixes == "none" or d is None:
            continue
        raw, _ = data.get((model, "none", ds), (None, None))
        if raw is None or (model, prefixes, ds) not in hybrid or (model, "none", ds) not in hybrid:
            continue
        dh = [a - b for a, b in zip(means(d["rows"]["hybrid"]), means(raw["rows"]["hybrid"]))]
        dsm = [a - b for a, b in zip(means(d["rows"]["semantic-only"]), means(raw["rows"]["semantic-only"]))]
        out.append(f"| {model} | {prefixes} | {ds} | {dh[0]:+.4f} / {dh[1]:+.4f} | {dsm[0]:+.4f} / {dsm[1]:+.4f} "
                   f"| {'yes' if abs(dh[0]) > NOISE[ds] else 'no'} |")
    print("\n".join(out))


if __name__ == "__main__":
    main()
