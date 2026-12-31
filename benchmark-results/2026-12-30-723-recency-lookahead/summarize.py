"""#723: recall's recency lookahead, eight arms (README.md).

    python3 summarize.py > results.md

Reads raw/<dataset>-k<k>-<arm>.log and .tsv (run.sh arms) and nothing else. The gates, the noise
bar and the decision rule are the ones README.md froze before any arm ran.
"""
import math
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw")

ARMS = ["L9", "L0", "L3", "L4", "L19", "L27", "m719", "pre719"]
L_ARMS = ["L0", "L3", "L4", "L9", "L19", "L27"]
ALTERNATIVES = ["L0", "L3", "L4", "L19", "L27"]
KS = [2, 5, 10]
CONFIGS = ["hybrid", "semantic-only", "hybrid-recency-off", "semantic-only-recency-off"]
SHARDS = {"lme-a": 119, "lme-b": 360, "locomo": 1535}
CONTROLS = {"hotpotqa": 200, "2wiki": 200}
CONTROL_ARMS = ["L9", "L0", "L27", "pre719"]
# decision dataset -> its shards
DATASETS = [("lme", "LongMemEval-S (0-499)", ["lme-a", "lme-b"]), ("locomo", "LoCoMo-10 turns", ["locomo"])]
CACHE_SHA = {
    "lme-a": "6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72",
    "lme-b": "fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617",
    "locomo": "c09c672f3ceda4eaf26fdd709bbe18af48d1e0224b5d639a9e662a40918f3432",
    "hotpotqa": "ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a",
    "2wiki": "6b90161dc2842344c17a067ad3e49951d06375f36b8998c895158f84d0097d98",
}
BANNER = {
    "L9": "9 (default)",
    "m719": "9 (the #719 merge's constant; the property is not read at this commit)",
    "pre719": "none (window re-sort of the first k hits, before #719)",
}
OVERFETCH = 4


def name(d, k, a):
    return "%s-k%d-%s" % (d, k, a)


def runs():
    out = []
    for d in SHARDS:
        for k in KS:
            for a in ARMS:
                out.append((d, k, a))
    for d in CONTROLS:
        for a in CONTROL_ARMS:
            out.append((d, 10, a))
    return out


def read_log(n):
    with open(os.path.join(RAW, n + ".log"), encoding="utf-8") as f:
        return f.read()


def read_rows(n):
    """configuration -> query -> (recall, rr, returned list); file order of queries kept."""
    out = {}
    with open(os.path.join(RAW, n + ".tsv"), encoding="utf-8") as f:
        header = f.readline().rstrip("\n").split("\t")
        for line in f:
            if not line.strip():
                continue
            r = dict(zip(header, line.rstrip("\n").split("\t")))
            if r["group"] != "lookahead":
                continue
            returned = [x for x in r.get("returned", "").split(",") if x]
            out.setdefault(r["configuration"], {})[r["query"]] = (
                float(r["recall"]), float(r["reciprocalRank"]), returned)
    return out


def fmt(x):
    return "%.4f" % x


def signed(x):
    return "%+.4f" % x


failures = []


def gate(ok, what):
    if not ok:
        failures.append(what)
    return ok


ROWS = {}
LOGS = {}
# A control run that FAILED is final (README log, 2026-12-31): reported with its error, and its gates
# are not evaluated. A failed timed run is a gate failure like any other.
failed_controls = []
for (d, k, a) in runs():
    n = name(d, k, a)
    LOGS[n] = read_log(n)
    if d in CONTROLS and "ARM FAILED" in LOGS[n]:
        err = re.search(r"^(Exception in thread .*|dataset '.*)$", LOGS[n], re.M)
        failed_controls.append((n, err.group(1) if err else "no error line"))
        continue
    ROWS[n] = read_rows(n)
ok_controls = {d for d in CONTROLS if all(name(d, 10, a) in ROWS for a in CONTROL_ARMS)}

# ---------------------------------------------------------------- G1, G2: each run's own banner
g1 = []
for (d, k, a) in runs():
    n = name(d, k, a)
    if n not in ROWS:
        continue
    log = LOGS[n]
    expected = SHARDS.get(d, CONTROLS.get(d))
    m = re.search(r"— (\d+) queries, (\d+) candidate documents, k=(\d+)", log)
    queries = int(m.group(1)) if m else -1
    t = re.search(r"(\d+) of (\d+) queries carry timestamps", log)
    timed = int(t.group(1)) if t else -1
    e = re.search(r"distinct texts cached, (\d+) to embed", log)
    to_embed = int(e.group(1)) if e else -1
    before = re.search(r"cache sha256 before: (\S+)", log)
    after = re.search(r"cache sha256 after: (\S+)", log)
    shas_ok = bool(before and after and before.group(1) == CACHE_SHA[d] == after.group(1))
    la = re.search(r"^Recency lookahead: (.*)$", log, re.M)
    lookahead = la.group(1).strip() if la else None
    want = BANNER.get(a, a[1:])
    host = re.search(r"^host=(\S+) cpu=(.*) nproc=(\d+) build=(\S+) commit=(\S+)", log, re.M)
    ok_banner = re.search(r"^=== .* OK: ", log, re.M) is not None and "ARM FAILED" not in log
    k_ok = m is not None and int(m.group(3)) == k
    per_config = all(len(ROWS[n].get(c, {})) == expected for c in CONFIGS)
    timed_ok = timed == (expected if d in SHARDS else 0)
    gate(queries == expected and per_config and k_ok, "G1 %s: %d queries scored, expected %d" % (n, queries, expected))
    gate(timed_ok, "G1 %s: %d timed queries" % (n, timed))
    gate(to_embed == 0, "G1 %s: %d texts to embed" % (n, to_embed))
    gate(shas_ok, "G1 %s: cache sha256 not the pinned one before and after" % n)
    gate(ok_banner, "G1 %s: no OK banner" % n)
    gate(lookahead == want, "G2 %s: lookahead line %r, expected %r" % (n, lookahead, want))
    g1.append((n, host.group(4) + " " + host.group(5) if host else "?", queries, timed, to_embed,
               "ok" if shas_ok else "MISMATCH", lookahead))

# ---------------------------------------------------------------- G3: one order under every L
def is_prefix(short, long_, k_short):
    return short == long_[:len(short)] and len(short) == min(k_short, len(long_))


g3_checked = 0
for d in SHARDS:
    for a in L_ARMS:
        r2, r5, r10 = (ROWS[name(d, k, a)] for k in KS)
        for c in CONFIGS:
            for q in r10[c]:
                g3_checked += 1
                ok = is_prefix(r2[c][q][2], r5[c][q][2], 2) and is_prefix(r5[c][q][2], r10[c][q][2], 5)
                gate(ok, "G3 %s %s %s %s: k=2 %s, k=5 %s, k=10 %s" % (d, a, c, q, r2[c][q][2], r5[c][q][2], r10[c][q][2]))

# ---------------------------------------------------------------- G4: L0 is recency off
g4_checked = 0
for d in list(SHARDS) + sorted(ok_controls):
    for k in (KS if d in SHARDS else [10]):
        rows = ROWS[name(d, k, "L0")]
        for on, off in (("hybrid", "hybrid-recency-off"), ("semantic-only", "semantic-only-recency-off")):
            for q in rows[on]:
                g4_checked += 1
                gate(rows[on][q][2] == rows[off][q][2], "G4 %s k=%d %s %s: %s vs %s" % (d, k, on, q, rows[on][q][2], rows[off][q][2]))

# ---------------------------------------------------------------- G5: recency off ignores L
g5_frozen = []
for d in SHARDS:
    for k in KS:
        base = ROWS[name(d, k, "L9")]
        for a in L_ARMS:
            rows = ROWS[name(d, k, a)]
            # G5a (amendment, README log): single channel only, where scores fall with position.
            c = "semantic-only-recency-off"
            same = all(rows[c][q][2] == base[c][q][2] for q in base[c])
            gate(same, "G5a %s k=%d %s: %s differs from L9" % (d, k, c, a))
            # The frozen G5 on hybrid, reported and not gating (README log).
            c = "hybrid-recency-off"
            differ = sum(1 for q in base[c] if rows[c][q][2] != base[c][q][2])
            if differ:
                g5_frozen.append("%s k=%d %s: %d of %d queries differ from L9" % (d, k, a, differ, len(base[c])))
                # The frozen G5 counts as a gate failure (review of #838), whatever the amendment says.
                gate(False, "G5 (frozen) hybrid-recency-off %s k=%d %s: %d of %d queries differ from L9"
                     % (d, k, a, differ, len(base[c])))

# ---------------------------------------------------------------- G6: untimed controls are flat
for d in sorted(ok_controls):
    base = ROWS[name(d, 10, "L9")]
    for a in ("L0", "L27"):
        rows = ROWS[name(d, 10, a)]
        for c in CONFIGS:
            same = all(rows[c][q][2] == base[c][q][2] for q in base[c])
            gate(same, "G6 %s %s: %s differs from L9" % (d, c, a))
    for c in ("hybrid", "semantic-only"):
        off = c + "-recency-off"
        same = all(base[c][q][2] == base[off][q][2] for q in base[c])
        gate(same, "G6 %s L9: %s differs from %s" % (d, c, off))

# ---------------------------------------------------------------- G7: determinism
rep = "lme-a-k10-L9-rep"
with open(os.path.join(RAW, rep + ".tsv"), "rb") as f1, open(os.path.join(RAW, "lme-a-k10-L9.tsv"), "rb") as f2:
    g7 = f1.read() == f2.read()
gate(g7, "G7 %s.tsv is not byte-identical to lme-a-k10-L9.tsv" % rep)
rep_log = read_log(rep)
gate(re.search(r"^=== .* OK: ", rep_log, re.M) is not None, "G7 %s: no OK banner" % rep)


# ---------------------------------------------------------------- per-query vectors
def per_query(dataset_shards, k, arm, config, metric):
    """query -> value, merged over the dataset's shards (each query in exactly one shard)."""
    out = {}
    for s in dataset_shards:
        for q, (rec, rr, _) in ROWS[name(s, k, arm)][config].items():
            assert q not in out, q
            out[q] = rec if metric == "recall" else rr
    return out


def mean(xs):
    return sum(xs) / len(xs)


def compare(shards, k, arm, config, metric, base_arm="L9", base_config=None):
    """(mean arm, mean base, delta, bar, beyond) over paired queries."""
    x = per_query(shards, k, arm, config, metric)
    b = per_query(shards, k, base_arm, base_config or config, metric)
    qs = sorted(b)
    n = len(qs)
    diffs = [x[q] - b[q] for q in qs]
    d = mean(diffs)
    sd = math.sqrt(sum((v - d) ** 2 for v in diffs) / (n - 1)) if n > 1 else 0.0
    bar = max(2.0 / n, 1.96 * sd / math.sqrt(n))
    better = sum(1 for v in diffs if v > 0)
    worse = sum(1 for v in diffs if v < 0)
    return mean([x[q] for q in qs]), mean([b[q] for q in qs]), d, bar, abs(d) > bar, n, better, worse


CELLS = [(k, m) for k in KS for m in ("recall", "rr")]
PRIMARY = [(10, "recall"), (10, "rr")]


def cell_label(k, m):
    return ("recall@%d" if m == "recall" else "MRR@%d") % k


out = []
p = out.append
p("# #723 results: the recency lookahead (generated by summarize.py; do not edit)")
p("")
p("## Gates (README \"Gates\")")
p("")
p("| run | build commit | queries | timed | to embed | cache sha256 | lookahead line |")
p("|---|---|---:|---:|---:|---|---|")
for row in g1:
    p("| `%s` | %s | %d | %d | %d | %s | %s |" % row)
p("")
p("- G3 one order under every lookahead (k=2 prefix of k=5 prefix of k=10), %d query-configurations: **%s**"
  % (g3_checked, "pass" if not any(f.startswith("G3") for f in failures) else "FAIL"))
p("- G4 `L0` equals recency off, %d query-configurations: **%s**"
  % (g4_checked, "pass" if not any(f.startswith("G4") for f in failures) else "FAIL"))
p("- G5 as frozen, recency-off rows identical across the six `L` arms: **%s** (a gate failure; the "
  "README log explains the wrong premise)" % ("pass" if not g5_frozen else "FAIL, %d arm-runs" % len(g5_frozen)))
for line in g5_frozen:
    p("  - hybrid-recency-off, " + line)
p("- G5a (amendment) `semantic-only-recency-off` identical across the six `L` arms: **%s**"
  % ("pass" if not any(f.startswith("G5a") for f in failures) else "FAIL"))
p("- G6 untimed controls identical across `L0`, `L9`, `L27` and to recency off: **%s**"
  % ("not evaluated: no control run completed" if not ok_controls
     else "pass" if not any(f.startswith("G6") for f in failures) else "FAIL"))
p("")
if failed_controls:
    p("Frozen-protocol deviations (README log): %d of %d control runs FAILED, which fails G1 as frozen, and "
      "the frozen G5 %s. As frozen, the record is therefore not interpreted. The results and decision "
      "below are gated on the timed runs only (G1-G4, G5a, G7 over the 72 timed runs and the replicate); "
      "whether that amended reading stands is for the reader." % (
          len(failed_controls), len(CONTROLS) * len(CONTROL_ARMS), "fails" if g5_frozen else "passes"))
else:
    p("Every frozen gate is evaluated over all %d runs, the controls included, and counted below. The "
      "frozen G5 %s: its premise was wrong for hybrid (README log, 2026-12-30T22:25Z and the "
      "correction of 2026-12-31)." % (len(runs()) + 1, "fails" if g5_frozen else "passes"))
p("")
for n_, err in failed_controls:
    p("- `%s` FAILED: `%s`" % (n_, err))
p("- G7 replicate byte-identical: **%s**" % ("pass" if g7 else "FAIL"))
p("")
if failures:
    p("## GATE FAILURES: nothing below is interpreted")
    p("")
    for f in failures[:200]:
        p("- " + f)
    if len(failures) > 200:
        p("- ... and %d more" % (len(failures) - 200))
    p("")

p("## Results")
p("")
p("Means over scored queries. Δ is the arm minus `L9` (the shipped constant) on the same queries; "
  "**bold** Δ is beyond noise: |Δ| > max(2/n, 1.96 x paired standard error). Each k is its own run.")
p("")
for key, title, shards in DATASETS:
    n = len(per_query(shards, 10, "L9", "hybrid", "rr"))
    for config in ("hybrid", "semantic-only"):
        p("### %s, n=%d, `%s`%s" % (title, n, config, " (decision)" if config == "hybrid" else " (reported, not decided on)"))
        p("")
        p("| arm | " + " | ".join(cell_label(k, m) for k, m in CELLS) + " |")
        p("|---|" + "---:|" * len(CELLS))
        rows = [(a, config) for a in ARMS] + [("L9", config + "-recency-off")]
        for a, c in rows:
            cells = []
            for k, m in CELLS:
                if a == "L9" and c == config:
                    v = mean(list(per_query(shards, k, "L9", config, m).values()))
                    cells.append(fmt(v))
                    continue
                xa, _, d, bar, beyond, _, _, _ = compare(shards, k, a, c, m, "L9", config)
                delta = signed(d)
                cells.append("%s (%s)" % (fmt(xa), "**%s**" % delta if beyond else delta))
            label = "recency off" if c.endswith("recency-off") else a
            p("| %s | %s |" % (label, " | ".join(cells)))
        p("")
        p("Noise bar per cell (max of 2/n and 1.96 x paired SE), and queries better / worse than `L9`:")
        p("")
        p("| arm | " + " | ".join(cell_label(k, m) for k, m in CELLS) + " |")
        p("|---|" + "---|" * len(CELLS))
        for a, c in [(a, config) for a in ARMS if a != "L9"] + [("L9", config + "-recency-off")]:
            cells = []
            for k, m in CELLS:
                _, _, d, bar, beyond, _, better, worse = compare(shards, k, a, c, m, "L9", config)
                cells.append("%s, %d/%d" % (fmt(bar), better, worse))
            label = "recency off" if c.endswith("recency-off") else a
            p("| %s | %s |" % (label, " | ".join(cells)))
        p("")

# ---------------------------------------------------------------- paging consistency
p("## Paging consistency (hybrid)")
p("")
p("Queries whose k=2 result is not the first two of their k=5 result, whose k=5 result is not the "
  "first five of their k=10 result, and whose page 1 (limit 5) shares a record with page 2 "
  "(places 6-10 of the k=10 recall, as the server fetches offset + limit); and the records so repeated.")
p("")
p("| dataset | arm | n | k2 not prefix of k5 | k5 not prefix of k10 | pages 1-2 overlap | records repeated |")
p("|---|---|---:|---:|---:|---:|---:|")
for key, title, shards in DATASETS:
    for a in ARMS:
        n2 = n5 = ov = rep_records = total = 0
        for s in shards:
            r2, r5, r10 = (ROWS[name(s, k, a)]["hybrid"] for k in KS)
            for q in r10:
                total += 1
                if not is_prefix(r2[q][2], r5[q][2], 2):
                    n2 += 1
                if not is_prefix(r5[q][2], r10[q][2], 5):
                    n5 += 1
                common = set(r5[q][2]) & set(r10[q][2][5:10])
                if common:
                    ov += 1
                    rep_records += len(common)
        p("| %s | %s | %d | %d | %d | %d | %d |" % (title, a, total, n2, n5, ov, rep_records))
p("")

# ---------------------------------------------------------------- untimed controls
p("## Untimed controls (no timestamps: no data, not no effect)")
p("")
if ok_controls:
    p("| dataset | arm | hybrid recall@10 | hybrid MRR@10 | semantic-only recall@10 | semantic-only MRR@10 |")
    p("|---|---|---:|---:|---:|---:|")
if not ok_controls:
    p("No control run completed (see the gates); nothing to show.")
for d in sorted(ok_controls):
    for a in CONTROL_ARMS:
        cells = []
        for c in ("hybrid", "semantic-only"):
            for m in ("recall", "rr"):
                cells.append(fmt(mean(list(per_query([d], 10, a, c, m).values()))))
        p("| %s | %s | %s |" % (d, a, " | ".join(cells)))
p("")

# ---------------------------------------------------------------- cost from source
p("## Cost per recall, from the source formula (not measured)")
p("")
p("Hybrid fetches `(k + L) x %d` candidates per retriever; a single channel `max(%dk, k + L)`; "
  "hydration places from the first `k + L` hits (`MemoryStore.reach`, `placeByLookahead`)." % (OVERFETCH, OVERFETCH))
p("")
p("| L | " + " | ".join("k=%d hybrid / single / hydrated" % k for k in KS) + " |")
p("|---:|" + "---|" * len(KS))
for L in (0, 3, 4, 9, 19, 27):
    p("| %d | %s |" % (L, " | ".join("%d / %d / %d" % ((k + L) * OVERFETCH, max(OVERFETCH * k, k + L), k + L) for k in KS)))
p("")

# ---------------------------------------------------------------- decision
p("## Decision (README \"Decision rule\", applied mechanically)")
p("")
if failures:
    p("**Not applied as frozen: %d gate failure(s) above.** What the rule would give is computed "
      "below for reference only; it is not a decision of this record (owner decision of 2026-12-31, "
      "README log: keep 9 meanwhile)." % len(failures))
    p("")
if True:
    qualified = []
    for x in ALTERNATIVES:
        verdicts = []
        for key, title, shards in DATASETS:
            beats = [cell_label(k, m) for k, m in PRIMARY
                     if (lambda r: r[4] and r[2] > 0)(compare(shards, k, x, "hybrid", m))]
            loses = [cell_label(k, m) for k, m in CELLS
                     if (lambda r: r[4] and r[2] < 0)(compare(shards, k, x, "hybrid", m))]
            verdicts.append((title, beats, loses))
        ok = all(v[1] for v in verdicts) and not any(v[2] for v in verdicts)
        if ok:
            qualified.append(x)
        p("- `%s`: %s -> %s" % (x, "; ".join(
            "%s beats in [%s], loses in [%s]" % (t, ", ".join(b) or "none", ", ".join(l) or "none")
            for t, b, l in verdicts), "**qualifies**" if ok else "does not qualify"))
    p("")
    if not qualified:
        p("**No lookahead qualifies%s.** No arm in {0, 3, 4, 19, 27} beat `L9` beyond noise "
          "in a primary cell on both LongMemEval-S and LoCoMo without losing a decision cell; this is "
          "not a proof that 9 is optimal." % ("" if failures else ": 9 stays"))
    else:
        def gain(x):
            return mean([compare(s, 10, x, "hybrid", "rr")[2] for _, _, s in DATASETS])
        p("**Qualified: %s.** Mean hybrid MRR@10 gain over the two datasets: %s. The choice is the "
          "owner's; this record does not change the constant." % (
              ", ".join("`%s`" % q for q in qualified), ", ".join("%s %s" % (q, signed(gain(q))) for q in qualified)))
    p("")
    for ref, cfg, label in (("pre719", "hybrid", "`pre719` (window re-sort)"),
                            ("L9", "hybrid-recency-off", "recency off")):
        verdicts = []
        for key, title, shards in DATASETS:
            beats = [cell_label(k, m) for k, m in PRIMARY
                     if (lambda r: r[4] and r[2] > 0)(compare(shards, k, ref, cfg, m, "L9", "hybrid"))]
            loses = [cell_label(k, m) for k, m in CELLS
                     if (lambda r: r[4] and r[2] < 0)(compare(shards, k, ref, cfg, m, "L9", "hybrid"))]
            verdicts.append((title, beats, loses))
        both = all(v[1] for v in verdicts)
        p("- %s against `L9`: %s -> %s" % (label, "; ".join(
            "%s better in [%s], worse in [%s]" % (t, ", ".join(b) or "none", ", ".join(l) or "none")
            for t, b, l in verdicts),
            "better on both datasets in a primary cell: a trade for the owner" if both else "not better on both datasets"))

print("\n".join(out))
sys.exit(0)
