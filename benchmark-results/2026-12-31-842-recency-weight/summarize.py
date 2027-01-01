"""#842: the recency weight on three timed datasets (README.md).

    python3 summarize.py > results.md

Reads raw/<shard>-k<k>.log and .tsv (run.sh arms), raw/beam-cache.sha256, and, for the drift check
only, #723's raw/ in ../2026-12-30-723-recency-lookahead. The gates, the noise bar and the decision
rule are the ones README.md froze before any run.
"""
import math
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw")
RAW_723 = os.path.join(HERE, "..", "2026-12-30-723-recency-lookahead", "raw")

KS = [2, 5, 10]
WEIGHTS = ["w0.0", "w0.2", "w0.4", "w0.6", "w0.8", "off"]
CANDIDATES = ["w0.0", "w0.2", "w0.4", "w0.6", "off"]
ROUTES = ["hybrid", "semantic-only"]
SHARDS = {"lme-a": 119, "lme-b": 360, "locomo": 1535, "beam": 355}
DATASETS = [("lme", "LongMemEval-S (0-499)", ["lme-a", "lme-b"]),
            ("locomo", "LoCoMo-10 turns", ["locomo"]),
            ("beam", "BEAM 100K", ["beam"])]
CACHE_SHA = {
    "lme-a": "6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72",
    "lme-b": "fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617",
    "locomo": "c09c672f3ceda4eaf26fdd709bbe18af48d1e0224b5d639a9e662a40918f3432",
}
CELLS = [(k, m) for k in KS for m in ("recall", "rr")]
PRIMARY = [(10, "recall"), (10, "rr")]


def name(d, k):
    return "%s-k%d" % (d, k)


def config(route, weight):
    return "%s-%s" % (route, weight)


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


def read_rows(path, group):
    out = {}
    with open(path, encoding="utf-8") as f:
        header = f.readline().rstrip("\n").split("\t")
        for line in f:
            if not line.strip():
                continue
            r = dict(zip(header, line.rstrip("\n").split("\t")))
            if r["group"] != group:
                continue
            returned = [x for x in r.get("returned", "").split(",") if x]
            out.setdefault(r["configuration"], {})[r["query"]] = (
                float(r["recall"]), float(r["reciprocalRank"]), returned)
    return out


failures = []


def gate(ok, what):
    if not ok:
        failures.append(what)


RUNS = [(d, k) for d in ("beam", "lme-a", "lme-b", "locomo") for k in KS]
LOGS = {name(d, k): read(os.path.join(RAW, name(d, k) + ".log")) for d, k in RUNS}
ROWS = {name(d, k): read_rows(os.path.join(RAW, name(d, k) + ".tsv"), "recency-weight") for d, k in RUNS}
BEAM_SHA = read(os.path.join(RAW, "beam-cache.sha256")).strip()

# ------------------------------------------------------------------ G1, G2
g1 = []
first_beam = name("beam", 2)
for d, k in RUNS:
    n = name(d, k)
    log = LOGS[n]
    m = re.search(r"— (\d+) queries, (\d+) candidate documents, k=(\d+)", log)
    queries = int(m.group(1)) if m else -1
    t = re.search(r"(\d+) of (\d+) queries carry timestamps", log)
    timed = int(t.group(1)) if t else -1
    e = re.search(r"distinct texts cached, (\d+) to embed", log)
    to_embed = int(e.group(1)) if e else -1
    before = re.search(r"cache sha256 before: (\S+)", log)
    after = re.search(r"cache sha256 after: (\S+)", log)
    want_sha = BEAM_SHA if d == "beam" else CACHE_SHA[d]
    if n == first_beam:
        shas_ok = bool(after and after.group(1) == want_sha)
    else:
        shas_ok = bool(before and after and before.group(1) == want_sha == after.group(1))
    la = re.search(r"^Recency lookahead: (.*)$", log, re.M)
    lookahead = la.group(1).strip() if la else None
    trunc = re.search(r"(\d+) texts exceeded the model's context window", log)
    expected = SHARDS[d]
    per_config = all(len(ROWS[n].get(config(r, w), {})) == expected for r in ROUTES for w in WEIGHTS)
    gate(queries == expected and per_config and m is not None and int(m.group(3)) == k,
         "G1 %s: %d queries, expected %d in every configuration" % (n, queries, expected))
    gate(timed == expected, "G1 %s: %d timed" % (n, timed))
    gate(to_embed == 0 or n == first_beam, "G1 %s: %d texts to embed" % (n, to_embed))
    gate(shas_ok, "G1 %s: cache sha256 not the expected one" % n)
    gate(re.search(r"^=== .* OK: ", log, re.M) is not None and "ARM FAILED" not in log, "G1 %s: no OK banner" % n)
    gate(lookahead == "9 (default)", "G2 %s: lookahead line %r" % (n, lookahead))
    for r in ROUTES:
        mode = "hybrid" if r == "hybrid" else "semantic"
        for w in WEIGHTS:
            want = "recency=off" if w == "off" else "recency=w=%.2f" % float(w[1:])
            line = re.search(r"^  %s\s+\S+\s+\S+\s+(.*)$" % re.escape(config(r, w)), log, re.M)
            ok = bool(line) and line.group(1).startswith(mode + " ") and (" %s " % want) in line.group(1)
            gate(ok, "G2 %s %s: settings line %r" % (n, config(r, w), line.group(1) if line else None))
    g1.append((n, queries, timed, to_embed, "ok" if shas_ok else "MISMATCH", lookahead,
               trunc.group(1) if trunc else "0"))


# ------------------------------------------------------------------ G3
def is_prefix(short, long_, k_short):
    return short == long_[:len(short)] and len(short) == min(k_short, len(long_))


g3 = 0
for d in SHARDS:
    r2, r5, r10 = (ROWS[name(d, k)] for k in KS)
    for r in ROUTES:
        for w in WEIGHTS:
            c = config(r, w)
            for q in r10[c]:
                g3 += 1
                gate(is_prefix(r2[c][q][2], r5[c][q][2], 2) and is_prefix(r5[c][q][2], r10[c][q][2], 5),
                     "G3 %s %s %s" % (d, c, q))

# ------------------------------------------------------------------ G4
with open(os.path.join(RAW, "lme-a-k10-rep.tsv"), "rb") as f1, open(os.path.join(RAW, "lme-a-k10.tsv"), "rb") as f2:
    g4 = f1.read() == f2.read()
gate(g4, "G4 lme-a-k10-rep.tsv is not byte-identical to lme-a-k10.tsv")
gate(re.search(r"^=== .* OK: ", read(os.path.join(RAW, "lme-a-k10-rep.log")), re.M) is not None,
     "G4 replicate has no OK banner")


# ------------------------------------------------------------------ statistics
def per_query(shards, k, c, metric):
    out = {}
    for s in shards:
        for q, (rec, rr, _) in ROWS[name(s, k)][c].items():
            out[q] = rec if metric == "recall" else rr
    return out


def mean(xs):
    return sum(xs) / len(xs)


def compare(shards, k, c, base, metric, only=None):
    x = per_query(shards, k, c, metric)
    b = per_query(shards, k, base, metric)
    qs = sorted(q for q in b if only is None or only(q))
    n = len(qs)
    diffs = [x[q] - b[q] for q in qs]
    d = mean(diffs)
    sd = math.sqrt(sum((v - d) ** 2 for v in diffs) / (n - 1)) if n > 1 else 0.0
    bar = max(2.0 / n, 1.96 * sd / math.sqrt(n))
    return mean([x[q] for q in qs]), d, bar, abs(d) > bar, n, sum(v > 0 for v in diffs), sum(v < 0 for v in diffs)


def label(k, m):
    return ("recall@%d" if m == "recall" else "MRR@%d") % k


def fmt(x):
    return "%.4f" % x


out = []
p = out.append
p("# #842 results: the recency weight (generated by summarize.py; do not edit)")
p("")
p("## Gates (README \"Gates\")")
p("")
p("| run | queries | timed | to embed | cache sha256 | lookahead | texts shortened to the window |")
p("|---|---:|---:|---:|---|---|---:|")
for row in g1:
    p("| `%s` | %d | %d | %d | %s | %s | %s |" % row)
p("")
p("BEAM's remaining vectors were embedded by `%s`, starting from the laptop's partial cache (512 of 6,077 "
  "texts, sha256 `f362415c…`, reused after the box's identity check; README log); the final cache's sha256 "
  "`%s` was checked before every later BEAM run." % (first_beam, BEAM_SHA))
p("")
p("- G3 one order per configuration (k=2 prefix of k=5 prefix of k=10), %d query-configurations: **%s**"
  % (g3, "pass" if not any(f.startswith("G3") for f in failures) else "FAIL"))
p("- G4 replicate byte-identical: **%s**" % ("pass" if g4 else "FAIL"))
p("- G1, G2: **%s**" % ("pass" if not any(f[:2] in ("G1", "G2") for f in failures) else "FAIL"))
p("")
if failures:
    p("## GATE FAILURES: nothing below is interpreted")
    p("")
    for f in failures[:200]:
        p("- " + f)
    p("")

p("## Results")
p("")
p("Means over scored queries; Δ is the configuration minus the same route's `w0.8` (the default) on the same "
  "queries; **bold** is beyond noise (|Δ| > max(2/n, 1.96 x paired SE)); each k its own run. "
  "`w` is `semanticWeight`, the weight on relevance.")
p("")
for key, title, shards in DATASETS:
    n = len(per_query(shards, 10, "hybrid-w0.8", "rr"))
    for r in ROUTES:
        base = config(r, "w0.8")
        p("### %s, n=%d, `%s`%s" % (title, n, r, " (decision route)" if r == "hybrid" else ""))
        p("")
        p("| w | " + " | ".join(label(k, m) for k, m in CELLS) + " |")
        p("|---|" + "---:|" * len(CELLS))
        for w in WEIGHTS:
            cells = []
            for k, m in CELLS:
                if w == "w0.8":
                    cells.append(fmt(mean(list(per_query(shards, k, base, m).values()))))
                    continue
                xa, d, bar, beyond, _, _, _ = compare(shards, k, config(r, w), base, m)
                delta = "%+.4f" % d
                cells.append("%s (%s)" % (fmt(xa), "**%s**" % delta if beyond else delta))
            p("| %s | %s |" % (w, " | ".join(cells)))
        p("")
        p("Bar, and queries better / worse than `w0.8`:")
        p("")
        p("| w | " + " | ".join(label(k, m) for k, m in CELLS) + " |")
        p("|---|" + "---|" * len(CELLS))
        for w in CANDIDATES:
            cells = []
            for k, m in CELLS:
                _, d, bar, _, _, better, worse = compare(shards, k, config(r, w), base, m)
                cells.append("%s, %d/%d" % (fmt(bar), better, worse))
            p("| %s | %s |" % (w, " | ".join(cells)))
        p("")

# ------------------------------------------------------------------ BEAM per type (reported)
p("## BEAM by question type (reported, not decided on), MRR@10, Δ against `w0.8`")
p("")
types = sorted({q.split("/")[1] for q in ROWS[name("beam", 10)]["hybrid-w0.8"]})
for r in ROUTES:
    base = config(r, "w0.8")
    p("`%s`:" % r)
    p("")
    p("| type | n | w0.8 | " + " | ".join(CANDIDATES) + " |")
    p("|---|---:|---:|" + "---:|" * len(CANDIDATES))
    for t in types:
        only = (lambda q, t=t: q.split("/")[1] == t)
        b = per_query(["beam"], 10, base, "rr")
        qs = [q for q in b if only(q)]
        cells = []
        for w in CANDIDATES:
            _, d, bar, beyond, _, _, _ = compare(["beam"], 10, config(r, w), base, "rr", only)
            cells.append("**%+.4f**" % d if beyond else "%+.4f" % d)
        p("| %s | %d | %s | %s |" % (t, len(qs), fmt(mean([b[q] for q in qs])), " | ".join(cells)))
    p("")

# ------------------------------------------------------------------ drift against #723 (reported)
p("## Drift check against #723's `L9` rows (reported, not gating)")
p("")
p("| shard | k | this record | #723 | identical returned lists |")
p("|---|---:|---|---|---|")
for s in ("lme-a", "lme-b", "locomo"):
    for k in KS:
        old = read_rows(os.path.join(RAW_723, "%s-k%d-L9.tsv" % (s, k)), "lookahead")
        new = ROWS[name(s, k)]
        for mine, theirs in (("hybrid-w0.8", "hybrid"), ("semantic-only-w0.8", "semantic-only"),
                             ("hybrid-off", "hybrid-recency-off"), ("semantic-only-off", "semantic-only-recency-off")):
            same = sum(1 for q in old[theirs] if new[mine][q][2] == old[theirs][q][2])
            p("| %s | %d | `%s` | `%s` | %d of %d |" % (s, k, mine, theirs, same, len(old[theirs])))
p("")

# ------------------------------------------------------------------ decision
p("## Decision (README \"Decision rule\", applied mechanically)")
p("")
if failures:
    p("**Not applied: %d gate failure(s) above.**" % len(failures))
else:
    qualified = []
    for x in CANDIDATES:
        verdicts = []
        for key, title, shards in DATASETS:
            beats = [label(k, m) for k, m in PRIMARY
                     if (lambda r: r[3] and r[1] > 0)(compare(shards, k, config("hybrid", x), "hybrid-w0.8", m))]
            loses = []
            for r in ROUTES:
                for k, m in CELLS:
                    res = compare(shards, k, config(r, x), config(r, "w0.8"), m)
                    if res[3] and res[1] < 0:
                        loses.append("%s %s" % (r, label(k, m)))
            verdicts.append((title, beats, loses))
        wins = sum(1 for v in verdicts if v[1])
        ok = wins >= 2 and not any(v[2] for v in verdicts)
        if ok:
            qualified.append(x)
        p("- `%s`: %s -> %s" % (x, "; ".join("%s beats in [%s], loses in [%s]" % (t, ", ".join(b) or "none", ", ".join(l) or "none")
                                            for t, b, l in verdicts), "**qualifies**" if ok else "does not qualify"))
    p("")
    if not qualified:
        p("**No candidate qualifies: 0.80 stays.** No weight in {0, 0.2, 0.4, 0.6, off} beat 0.80 beyond noise "
          "in a hybrid primary cell on two of the three datasets without losing a decision cell on any; "
          "a null at these n, not proof that 0.80 is best.")
    else:
        def gain(x):
            return mean([compare(s, 10, config("hybrid", x), "hybrid-w0.8", "rr")[1] for _, _, s in DATASETS])
        # The tie band: the largest of the three datasets' noise bars on hybrid MRR@10 (README rule).
        bars = max(compare(s, 10, config("hybrid", x), "hybrid-w0.8", "rr")[2]
                   for _, _, s in DATASETS for x in qualified)
        best = max(gain(x) for x in qualified)
        near = [x for x in qualified if best - gain(x) <= bars]
        order = {"w0.6": 0, "off": 1, "w0.4": 2, "w0.2": 3, "w0.0": 4}
        chosen = sorted(near, key=lambda x: (abs((1.0 if x == "off" else float(x[1:])) - 0.8), order[x]))[0]
        p("**Qualified: %s.** Mean hybrid MRR@10 gain: %s. By the rule the recommendation is `%s`; "
          "changing the default is the owner's decision, not this record's." % (
              ", ".join("`%s`" % q for q in qualified), ", ".join("%s %+.4f" % (q, gain(q)) for q in qualified), chosen))
    p("")
    p("Semantic route alone (reported; does not change the default):")
    p("")
    for x in CANDIDATES:
        rows = []
        for key, title, shards in DATASETS:
            res = compare(shards, 10, config("semantic-only", x), "semantic-only-w0.8", "rr")
            rows.append("%s %s%+.4f%s" % (title, "**" if res[3] else "", res[1], "**" if res[3] else ""))
        p("- `%s` MRR@10: %s" % (x, "; ".join(rows)))

print("\n".join(out))
sys.exit(0)
