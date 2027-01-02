"""Definitive campaign results, re-derived from every archived result file. No recalled numbers.

    python3 regenerate_table.py                 # the campaign's results table -> RESULTS.txt (unchanged)
    python3 regenerate_table.py --evidence      # write docs/evidence.md from benchmark-results/
    python3 regenerate_table.py --readme        # rewrite README.md's generated benchmark block
    python3 regenerate_table.py --check         # exit 1 if docs/evidence.md or README.md's benchmark
                                                # block differs from a fresh rendering, or if a doc
                                                # (docs/**, README.md) gained a hand-typed measurement

The evidence page (#63) is rendered from committed raw files only: the campaign's result JSON under
this directory's raw/ and memory-bench/harness/results/, and every replicate manifest under
benchmark-results/ re-summarised from its raw results through memory-bench/vps/summarize_replicates.py.
The committed summary.json files are not read; every number on the page is recomputed from the
results files they summarise. A provenance field the raw files do not carry is printed as
"not recorded"; nothing is filled in from a README.
"""
import argparse, collections, difflib, glob, json, math, os, re, statistics as st, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.realpath(os.path.join(HERE, "..", ".."))
RESULTS_DIR = os.path.join(REPO_ROOT, "benchmark-results")
EVIDENCE_PAGE = os.path.join(REPO_ROOT, "docs", "evidence.md")
README = os.path.join(REPO_ROOT, "README.md")
ROOTS = [os.path.join(HERE, "raw"), os.path.join(REPO_ROOT, "memory-bench", "harness", "results")]

sys.path.insert(0, os.path.join(REPO_ROOT, "memory-bench", "vps"))
sys.path.insert(0, os.path.join(REPO_ROOT, "memory-bench", "harness"))
import summarize_replicates as sr  # noqa: E402  (memory-bench/vps)
from model_ids import is_dated  # noqa: E402  (memory-bench/harness)

NOT_RECORDED = "not recorded"


def rel(path):
    return os.path.relpath(path, REPO_ROOT).replace(os.sep, "/")


# --------------------------------------------------------------------------------------------------
# The 2026-09 campaign (the original table)
# --------------------------------------------------------------------------------------------------

def score(d):
    if "individual_results" in d:
        rs = [r["subem"] for r in d["individual_results"] if "subem" in r]
        return (100*sum(rs)/len(rs), len(rs)) if rs else (None, 0)
    if "overall" in d:
        return d["overall"].get("subem"), d["overall"].get("n")
    return None, 0


def load_campaign_runs():
    """run_tag -> the first completed result file seen for it, roots in ROOTS order. Within a root
    the files are read in sorted order, so the choice does not depend on the filesystem."""
    runs = {}
    for root in ROOTS:
        for f in sorted(glob.glob(os.path.join(root, "**", "*.json"), recursive=True)):
            b = os.path.basename(f)
            if b.startswith("partial_"): continue
            try: d = json.load(open(f))
            except Exception: continue
            if not isinstance(d, dict): continue
            cfg = d.get("config") or {}
            tag = d.get("run_tag") or cfg.get("run_tag") or b
            s, n = score(d)
            if s is None or not n or n < 100: continue
            if tag in runs: continue
            runs[tag] = {"score": s, "n": n, "prompt": cfg.get("prompt"),
                         "reader": cfg.get("model") or cfg.get("hippo_llm"),
                         "reader_resolved": d.get("reader_models_resolved"),
                         "timestamp": d.get("timestamp"), "file": rel(f),
                         "competency": d.get("competency")}
    return runs


ARMS = [
 (lambda t: t.startswith("ours-bench"),                    "CANTOR, benchmark prompt"),
 (lambda t: t.startswith("decisive-armA"),                 "CANTOR, deployable prompt"),
 (lambda t: re.match(r"lww-r\d$", t),                      "Last-write-wins"),
 (lambda t: t.startswith("bridge-cantor-newjar"),          "CANTOR, second host (bridge)"),
 (lambda t: t.startswith("decisive-armB"),                 "CANTOR without adjudication"),
 (lambda t: t.startswith("armC-chunks"),                   "Plain chunk retrieval"),
 (lambda t: t.startswith("hippo-") and "bench" not in t and "diag" not in t and "stock" not in t and "cap8k" not in t,
                                                            "HippoRAG-v2, deployable"),
 (lambda t: t == "hippo-cfg-bench",                        "HippoRAG-v2, benchmark prompt"),
 (lambda t: t.startswith("lc-production-example"),         "Long context gpt-4.1-mini, deployable"),
 (lambda t: t.startswith("lc-bench"),                      "Long context gpt-4.1-mini, benchmark"),
 (lambda t: t.startswith("gpt5mini-longcontext"),          "Long context gpt-5-mini, deployable*"),

 (lambda t: t.startswith("a10-nocanon"),                   "CANTOR, canonicalisation off (2 samples)"),
]


def agg(runs, pred, label):
    tags = sorted(t for t in runs if pred(t))
    if not tags: return None
    sc = [runs[t]["score"] for t in tags]
    m = st.mean(sc); sd = st.stdev(sc) if len(sc) > 1 else None
    return {"label": label, "mean": m, "sd": sd, "n": len(sc), "tags": tags}


def g5_bench(runs):
    # gpt-5-mini benchmark prompt was run one process PER SAMPLE, so its 8 files are 8 samples of a
    # single run, not 8 replicates. The arm score is the mean over samples (800 questions); a
    # standard deviation across samples is a spread of task difficulty, not an error bar.
    tags = sorted(t for t in runs if t.startswith("g5bench-") or t == "g5-bench-sh6k")
    if not tags: return None
    return {"label": "Long context gpt-5-mini, benchmark*", "mean": st.mean(runs[t]["score"] for t in tags),
            "sd": None, "n": 1, "tags": tags}


def a2_generality(runs):
    a2 = collections.defaultdict(list)
    for t, r in runs.items():
        m = re.match(r"gen-(true|false)(?:-r(\d+))?-s(\d+)o(\d+)$", t)
        if m: a2[(m.group(1), int(m.group(2) or 1))].append((int(m.group(3)), r["score"], r["n"], t))
    merged = collections.defaultdict(list)
    tags = collections.defaultdict(list)
    for (arm, run), parts in sorted(a2.items()):
        tot = sum(s*n for _, s, n, _ in parts); N = sum(n for _, _, n, _ in parts)
        merged[arm].append(tot/N)
        tags[arm] += [t for *_, t in parts]
    return merged, tags


def campaign_table(runs):
    out = ["CONFLICT_RESOLUTION\n" + "="*78, f"{'arm':46s} {'mean':>7s} {'sd':>6s} {'n':>3s}"]
    for p, l in ARMS:
        r = agg(runs, p, l)
        if r:
            sd = f"{r['sd']:.2f}" if r["sd"] else "  --"
            out.append(f"{r['label']:46s} {r['mean']:7.2f} {sd:>6s} {r['n']:3d}")
    g5 = g5_bench(runs)
    if g5:
        out.append(f"{g5['label']:46s} {g5['mean']:7.2f} {'  --':>6s} {1:3d}"
                   f"   (8 samples x 100 q, single run)")
    out.append("\nACCURATE_RETRIEVAL (A2 generality)\n" + "="*78)
    merged, _ = a2_generality(runs)
    for arm in ("true", "false"):
        v = merged[arm]
        out.append(f"  supersede={arm:5s} mean={st.mean(v):6.2f} sd={st.stdev(v):.2f} n={len(v)} runs={[round(x,2) for x in v]}")
    t_, f_ = merged["true"], merged["false"]
    d = st.mean(t_)-st.mean(f_)
    SS = sum((x-st.mean(t_))**2 for x in t_)+sum((x-st.mean(f_))**2 for x in f_)
    sd = math.sqrt(SS/(len(t_)+len(f_)-2)); se = sd*math.sqrt(1/len(t_)+1/len(f_))
    out.append(f"  difference {d:+.2f}  95% CI [{d-2.776*se:+.2f}, {d+2.776*se:+.2f}]")
    out.append(f"\n* gpt-5-mini arms received 2048 answer tokens, not 10. Not budget-matched.")
    out.append(f"\ntotal completed runs archived: {len(runs)}")
    return "\n".join(out)


# --------------------------------------------------------------------------------------------------
# The evidence page
# --------------------------------------------------------------------------------------------------

E110_CUTOFF = "2026-10-31"


def fmt(x, digits=2):
    return "—" if x is None else f"{x:.{digits}f}"


def readers_cell(requested, resolved):
    """The reader snapshot the vendor reported, or "not recorded" with the id that was asked for.
    An alias asked for is flagged: the cell falls under the E110 caveat."""
    served = sorted({m for r in resolved for m in (r or {})})
    asked = sorted({m for m in requested if m})
    if served and all(resolved):
        return ", ".join(f"`{m}`" for m in served)
    note = NOT_RECORDED
    if asked:
        note += " (requested " + ", ".join(f"`{m}`" + ("" if is_dated(m) else ", an alias") for m in asked) + ")"
    return note


def set_cell(values, code=True):
    vals = sorted({v for v in values if v})
    if not vals or any(not v for v in values):
        if vals:
            return ", ".join(f"`{v}`" if code else v for v in vals) + f"; {NOT_RECORDED} for some"
        return NOT_RECORDED
    return ", ".join(f"`{v}`" if code else v for v in vals)


def dates_cell(timestamps):
    days = sorted({t[:10] for t in timestamps if t})
    if not days:
        return NOT_RECORDED
    s = days[0] if len(days) == 1 else f"{days[0]} – {days[-1]}"
    if any(not t for t in timestamps):
        s += f"; {NOT_RECORDED} for some"
    return s


def e110_flag(requested, resolved, timestamps):
    """True when any replicate of the cell addressed the reader by an alias with no response-named
    snapshot recorded, or ran before the 2026-10-31 cutoff."""
    alias = any(not res and not is_dated(req) for req, res in zip(requested, resolved))
    early = any(t and t[:10] < E110_CUTOFF for t in timestamps)
    return alias or early


def manifest_cells():
    """Every replicate manifest under benchmark-results/, re-summarised from its raw results."""
    cells = []
    for path in sorted(glob.glob(os.path.join(RESULTS_DIR, "**", "replicates*.json"), recursive=True)):
        manifest = json.load(open(path, encoding="utf-8"))
        base = os.path.dirname(path)
        requested = manifest.get("requested") or len(manifest["replicates"])
        reps = sorted((sr.summarise_replicate(e, base) for e in manifest["replicates"]), key=lambda r: r["label"])
        for i in range(len(reps), requested):
            reps.append({"label": f"(replicate {i + 1})", "dir": "", "box_type": "", "jar_sha256": "",
                         "commit": "", "status": "missing", "reason": "never started"})
        cells.append(cell_from_replicates(rel(path), manifest.get("arm"), manifest.get("competency"), requested, reps))
    return cells


def cell_from_replicates(source, arm, competency, requested, reps):
    a = sr.aggregate(reps, requested)
    ok = [r for r in reps if r["status"] == "ok"]
    present = [r for r in reps if r["status"] != "missing"]
    requested_readers = [r.get("reader_model") for r in present]
    resolved = [r.get("reader_models_resolved") for r in present]
    timestamps = [r.get("timestamp") for r in present]
    splits = {r.get("split") for r in ok}
    deviating = [r for r in present if r.get("judge_deviation")]
    return {
        "source": source, "arm": arm, "competency": competency,
        "split": splits.pop() if len(splits) == 1 else None,
        "metric": a.get("metric"), "mean": a.get("score_mean"), "sd": a.get("score_sd"),
        "ci": a.get("score_ci95"), "completed": a["completed"], "requested": requested,
        "missing": a["missing"], "damaged": a["damaged"],
        "prompt": set_cell([r.get("prompt") or r.get("arm") for r in present]) if present else NOT_RECORDED,
        "reader": readers_cell(requested_readers, resolved) if present else NOT_RECORDED,
        "jar": set_cell([(r.get("jar_sha256") or "")[:12] for r in present]) if present else NOT_RECORDED,
        "box": set_cell([r.get("box_type") if r.get("box_type") not in (None, "", "unknown", "—") else None
                         for r in present], code=False) if present else NOT_RECORDED,
        "dates": dates_cell(timestamps) if present else NOT_RECORDED,
        "e110": e110_flag(requested_readers, resolved, timestamps) if present else False,
        "floor_arm": "floor" in (arm or "").lower(),
        # judged by a model other than the benchmark's hosted pin (#318): its own labelled table
        "deviation": bool(a.get("judge_deviation")),
        "judge": set_cell([r.get("judge_configured") for r in deviating]) if deviating else "",
        "judge_pin": set_cell([(r.get("judge_protocol") or {}).get("pinned") for r in deviating]) if deviating else "",
    }


def unmanifested_result_cells():
    """Result files in benchmark-results/ that no manifest names, in records whose own regenerate.sh
    reads them as a single run. Each is summarised as an n=1 replicate."""
    named = set()
    for path in glob.glob(os.path.join(RESULTS_DIR, "**", "replicates*.json"), recursive=True):
        base = os.path.dirname(path)
        for e in json.load(open(path, encoding="utf-8"))["replicates"]:
            named.add(os.path.realpath(os.path.join(base, e["dir"])))
    cells = []
    # The oracle-split control (G12, #78): one run, no manifest; its regenerate.sh reads it directly.
    for record in ("2026-11-02-g12-oracle-split-control",):
        for d in sorted(glob.glob(os.path.join(RESULTS_DIR, record, "raw", "*"))):
            if not os.path.isdir(d) or os.path.realpath(d) in named or not glob.glob(os.path.join(d, "results_*.json")):
                continue
            rep = sr.summarise_replicate({"label": os.path.basename(d), "dir": os.path.basename(d)}, os.path.dirname(d))
            cell = cell_from_replicates(rel(d), "oracle-split control (single run)", "LongMemEval", 1, [rep])
            cell["box"] = NOT_RECORDED  # the directory name is not a recorded box type
            cells.append(cell)
    return cells


def attach_floors(cells):
    """A floor is a no-memory arm (its manifest's arm name says floor) on the same benchmark, split,
    metric and judge protocol; it is shown beside every arm it matches, with its source. A floor judged
    off the benchmark's pin never stands beside a protocol arm, nor the reverse (#318)."""
    def key(c):
        return (c["competency"], c["split"], c["metric"], bool(c.get("deviation")))

    floors = {}
    for c in cells:
        if c["floor_arm"] and c["mean"] is not None:
            floors.setdefault(key(c), c)
    for c in cells:
        f = None if c["floor_arm"] else floors.get(key(c))
        c["floor"] = f"{fmt(f['mean'])} (`{f['source']}`)" if f else NOT_RECORDED


def campaign_cells(runs):
    cells = []
    groups = []
    for p, l in ARMS:
        r = agg(runs, p, l)
        if r: groups.append(r)
    g5 = g5_bench(runs)
    if g5: groups.append(g5)
    merged, tags = a2_generality(runs)
    for arm in ("true", "false"):
        v = merged[arm]
        if v:
            groups.append({"label": f"CANTOR, A2 generality, supersede={arm}", "mean": st.mean(v),
                           "sd": st.stdev(v) if len(v) > 1 else None, "n": len(v), "tags": tags[arm]})
    for g in groups:
        rs = [runs[t] for t in g["tags"]]
        comp = sorted({r["competency"] or "Conflict_Resolution" for r in rs})
        requested = [r["reader"] for r in rs]
        resolved = [r["reader_resolved"] for r in rs]
        timestamps = [r["timestamp"] for r in rs]
        cells.append({
            "source": "benchmark-results/2026-09-sota-campaign/regenerate_table.py", "arm": g["label"],
            "competency": ", ".join(comp), "split": None, "metric": "SubEM",
            "mean": round(g["mean"], 2), "sd": None if g["sd"] is None else round(g["sd"], 2), "ci": None,
            "completed": g["n"], "requested": None, "missing": [], "damaged": [],
            "prompt": set_cell([r["prompt"] for r in rs]), "reader": readers_cell(requested, resolved),
            "jar": NOT_RECORDED, "box": NOT_RECORDED, "dates": dates_cell(timestamps),
            "e110": e110_flag(requested, resolved, timestamps), "floor": NOT_RECORDED,
            "files": len(rs), "deviation": False,
        })
    return cells


# Records with no cell on the page, and why. Text only: no number belongs here.
UNCOVERED_REASON = {
    "2026-12-31-842-recency-weight": "recency weight 0-0.8 and off on LongMemEval-S, LoCoMo and BEAM 100K; recency off qualifies under the frozen rule and is the default since #842 (owner decision); retrieval only, no reader-quality or timing claim",
    "2026-12-31-844-fused-rerank-equivalence": "list-by-list equivalence of the named fused-score re-rank against #723's raw lists on LongMemEval-S and LoCoMo; retrieval only, no reader-quality or timing claim",
    "2026-12-30-723-recency-lookahead": "recency-lookahead arms on LongMemEval-S and LoCoMo with untimed controls; as frozen not interpreted (gates G5 and G6 fail, one cause, #844), 9 kept by owner decision; retrieval only, no reader-quality or timing claim",
    "2026-12-31-trunk-rebuild-storage": "laptop functional counts of stored trunk versions, inventory bytes and heap after 20 rebuilds, before and after #840; no latency claim",
    "2027-01-01-447-dialogue-summary-faithfulness": "laptop NLI faithfulness of eleven local session-summary models on 100 SAMSum and 100 DialogSum test dialogues against the human references; null, no model qualified; quality only, no timing claim",
    "2026-12-30-trunk-write-latency": "native HTTP write latency with and without concurrent trunk rebuilds; attempts 1 to 3 retained as failures, attempts 4 to 6 (before #656 and two rebuild designs, one ccx33 each) re-derived by the frozen reporter; synthetic workload, no production SLA claim",
    "2026-12-30-context-slices": "native evidence-delivery and exact combined-text budget conformance for diagnostic slice policies; no recommended allocation, reader-quality or latency claim",
    "2026-12-30-index-selector-parity": "published native evidence-turn availability under exact index budgets; neither static selector passes the frozen parity gate, no reader accuracy or latency claim",
    "2026-12-30-current-version-coverage": "complete native correction delivery and bounded-context warning conformance on two edit datasets; small-budget refusals retained, no reader quality or default qualification",
    "2026-12-30-occupancy-reader": "incomplete native reader attempt; partial progress retained, no accuracy or quota-effectiveness qualification",
    "2026-12-30-retrieval-quota-sweep": "in-process retrieval trust-quota sweep on PoisonedRAG/NQ; q=0.3 keeps clean-evidence recall within the frozen bound in hybrid mode and misses it in semantic mode; local-reader arm: with Qwen3 1.7B the clean control scored 48/100, below the frozen 50 floor; with Qwen3 8B the control passed at 50/100, q=0.3 scored 26/100 and missed the frozen 5% bound (AMENDMENT-3), and a post-hoc q=0.0 arm (AMENDMENT-4, chosen after that miss; with provenance labels it removes all known poison) scored 48/100, recovering the clean control",
    "2026-12-30-judge-agreement": "retrospective complete paired-verdict agreement on E112 answers; GPT-5 changes model and prompt, no vendor-score correction or LoCoMo qualification",
    "2026-12-30-tiered-context": "native-session representation and scoped-expansion conformance; actual-token overruns and additional expansion costs retained, no reader-quality or hard-token-budget qualification",
    "2026-12-30-dream-stage-applicability": "per-stage native-dialogue proposal counts and citation conformance; no accepted generation or reader-quality qualification",
    "2026-12-31-predicate-fragmentation": "retrospective count of predicate spellings inside and outside the fed-back top 80 on the committed CR claim sets; two of eight samples, no gold-answer dependence or accuracy claim",
    "2026-12-31-predicate-consolidation-dry-run": "listing of the production dry-run plans #812 retained, with evidence counts and fragmentation before and after; nothing applied, one dataset, no CR accuracy claim",
    "2026-12-30-domain-agreement": "retrospective source-grounded predicate safety screen and production dry-run evidence counts; incomplete label coverage, no applied-pass CR accuracy or cross-dataset qualification",
    "2026-12-30-recipe-rebuild": "full equal-dimension embedding-recipe rebuild, real-model parity and descriptive component cost on one native scope; no retrieval-quality or deployment latency claim",
    "2026-12-30-claim-neighbourhood": "same-host indexed claim-graph preparation comparison with ordered walk oracle; no scope-union, retrieval-quality or server latency claim",
    "2026-12-30-admission-quota-poisoning": "full published admission-quota conformance: cap 100 remains insufficient, with measured gold-retrieval cost; zero-admission arms preserve clean gold hits and eliminate observed contamination; not reader accuracy or performance",
    "2026-12-30-trajectory-outcome-preflight": "published prior-task file-localisation proxy; outcome filtering fails the frozen two-dataset adoption rule, so the quality-default proposal stops and X2 is not run; not agent resolve rate",
    "2026-12-30-mixed-retrieval": "mixed-paragraph retrieval oracle improves two sources under the frozen gate; real router recovery remains unmeasured, with no reader-quality or performance claim",
    "2026-12-30-exact-index-budget": "exact configured index token budgets with independent tokenizer and navigation checks; no retrieval-quality or performance claim",
    "2026-12-30-c12-paired-collateral": "scripted source-forgetting conformance on artificial paired LongMemEval-S histories and native LoCoMo; strict raw-loss failure and the existing approved C12 rule reported separately, not reader quality or timing",
    "2026-12-30-cost-instrumentation": "live local accounting on all three harnesses, with independent completion-log reconciliation; instrumentation only, not reader quality or latency qualification",
    "2026-12-30-near-duplicate-cuts": "frozen selection of the near-duplicate gate's cosine and Jaccard cuts on published dev pairs, with held-out admission rates against exact-hash; not downstream reader accuracy or latency",
    "2026-12-27-near-duplicate-admission": "labelled admission-gate comparison on pinned published pairs, with retained null and false-refusal observations; not downstream reader accuracy or latency",
    "2026-12-25-session-search": "published conversation evidence-turn retrieval with a fixed keyword constructor; primary null and separate match-mode sensitivity, not reader accuracy or latency",
    "2026-12-25-floor-checkpoints": "local structural checkpoint counts and published-vector cold-restore parity; not physical disk I/O, latency or reader accuracy",
    "2026-12-24-principal-poisoning": "credential-bound retrieval conformance on the pinned poisoning fixture, with actual hits, complete restore inventories and grant journals; not reader accuracy or evaluator-overhead evidence",
    "2026-12-23-live-floor": "durable-floor conformance on SeaweedFS and live R2, with restore observations and verified cleanup; not reader accuracy or a performance comparison",
    "2026-12-22-validator-citations": "literal positional citation validation on pinned published source changes and unavailable-source controls; not a reader-scored arm or semantic-truth claim",
    "2026-12-18-capped-reader-budget": "fixed capped-index token-budget qualification with an independent tokenizer oracle; no reader-accuracy or latency claim",
    "2026-12-18-authority-poisoning": "authority admission and actual-recall conformance on the published poisoning fixture; not reader accuracy or a performance claim",
    "2026-12-19-projection-poisoning": "projection FILE_EDIT admission, version history, refused-file preservation and actual-recall conformance on the published poisoning fixture; not reader accuracy or performance",
    "2026-12-19-shell-startup": "warm-JVM shell readiness passes on the recorded dev desktop; all observations and the corrected eager-model failure are retained; no native cold-start claim",
    "2026-09-01-retrieval-ablation-vps": "retrieval recall/MRR sweeps in text logs; not a reader-scored arm",
    "2026-09-01-retrieval-floor-sweep.md": "superseded smoke-test sweep on the hand-written corpus",
    "2026-09-02-embedder-ladder": "retrieval recall/MRR in text logs; not a reader-scored arm",
    "2026-09-02-longmemeval-full": "retrieval recall/MRR in text logs; not a reader-scored arm",
    "2026-09-03-memoryagentbench-first": "single runs with no replicate manifest or derivation script",
    "2026-09-06-runtime-composition": "pass/fail composition check, not a scored arm",
    "2026-09-07-selective-forgetting-sota": "single runs with no replicate manifest or derivation script",
    "2026-10-31-w0.1-embedder-requal": "retrieval recall/MRR re-qualification; not a reader-scored arm",
    "2026-11-02-g9-judge-leniency": "judge deltas on E112 answers; GPT-5 changes model and prompt, not a new reader arm",
    "2026-11-02-projection-render": "render timings, not an accuracy arm",
    "2026-12-14-index-token-cost": "oracle-checked index token counts and developer-host render timings; not an accuracy arm",
    "2026-11-02-w1.10-mem0-oss": "stopped incomplete; the record reports no accuracy",
    "2026-11-02-w1.11-beam": "not run; no raw results committed",
    "2026-11-02-w1.5-long-session": "not run; no raw results committed",
    "2026-11-03-local-extraction-s1": "local fact-extraction fidelity scored without a reader (#134 S1); not a reader-scored arm",
    "2026-11-03-okf-export": "export round-trip check, not an accuracy arm",
    "2026-11-04-index-scale-impact": "offline replay of the #200 score-scale bug's effect on recorded arms (#210); not an accuracy arm",
    "2026-11-04-local-rerank-s3": "retrieval recall/MRR with and without local rerankers (#134 S3); not a reader-scored arm",
    "2026-11-04-defect-hunt": "defect-hunt findings by class (sites examined, bugs, issues); not a measurement",
    "2026-11-04-w3.8-gold-survival": "lifecycle gold-survival check, not an accuracy arm",
    "2026-11-05-embedder-quality-184": "retrieval recall/MRR of candidate default embedders (#184 section 4.1); not a reader-scored arm",
    "2026-11-07-derived-leak": "derived-record leak rate after a sampled forget, per derived-source policy (#267); not a reader-scored arm",
    "2026-11-08-derived-leak-stage0": "#267 stage 0 (C8): leak and collateral loss after a sampled forget, per serving arm; not a reader-scored arm",
    "2026-11-08-derived-leak-stage0b": "#267 stage 0b: stage 0 arms under an evidence-based collateral rule on a disjoint forget set; not a reader-scored arm",
    "2026-11-08-c3-c5-derivative-keys": "gold-evidence coverage and answer containment of published derivatives against raw turns at fixed token budgets (C3 #281, C5 #266); not a reader-scored arm",
    "2026-11-08-x1-partition-vs-global": "#288 X1 step 1: best-in-record retrieval accuracy, oracle partition vs global BM25 store; no reader model",
    "2026-12-03-226-blend-normalisation": "#226 blend normalisation: retrieval recall/MRR of three relevance normalisations before the recency blend; not a reader-scored arm",
    "2026-12-05-268-poisoning-compaction": "#268 (a): operator facts an attacker's lower-trust restatements retire through a compaction pass on the PoisonedRAG / BEIR-NQ fixture; not a reader-scored arm",
    "2026-12-07-268-compaction-inert": "#268 (b): records the gated compaction pass retires against the same pass without the gates on LongMemEval-S, one authority and one trust, with pin, trust and write-policy controls; not a reader-scored arm",
    "2026-12-05-330-339-vector-store-parity": "#330/#339: vector collection bytes per write, record text on disk and recall ranking parity across the #379 and #516 changes on LongMemEval-S and HotpotQA; not a reader-scored arm",
    "2026-12-05-277-c11-claim-survival": "#277 C11: claims current and retrievable after the episodic consolidation pass on LoCoMo-10 and LongMemEval-S (verbatim summariser); not a reader-scored arm",
    "2026-12-05-282-event-time-sections": "#282 C14 deterministic leg: section date-span, global order inversions, leak and collateral of the consolidation tier cut in arrival, event-time and session order; not a reader-scored arm",
    "2026-12-05-283-section-size-sweep": "#283 C16: leak, collateral, summariser calls and section input length across consolidation section sizes 2/4/8/16 (verbatim summariser); not a reader-scored arm",
    "2026-12-06-277-c11-latest-event": "#277 C11 follow-up: claims current and retrievable after the episodic consolidation pass, validity read after each case's latest event; not a reader-scored arm",
    "2026-12-08-277-c11-fold-at-latest-event": "#277 C11 second follow-up: claims offered to, kept out of and current after the episodic consolidation pass run after each case's latest event; not a reader-scored arm",
    "2026-12-04-c12-session-facts": "#278 C12 session path with facts on: exclusive leak and collateral loss after forgetting sampled gold turns through the session; not a reader-scored arm",
    "2026-12-06-458-s1-resolution-cost": "#458 S1 (proposal section 13): per-request cost of credential identity, principals mode against token mode through wrk on one ccx33; a null within the A/A spread; not a reader-scored arm",
    "2026-12-07-339-write-latency": "#339: store-level remember latency with the vector write log on (main) and forced off, JMH on one ccx33, derived by the record's summarize.py; not a reader-scored arm",
    "2026-12-11-726-provider-index": "#726: provider re-index component latency, same-host JMH control/candidate with source and jar hashes, derived by the record's summarize.py; not a reader-scored arm",
    "2026-12-05-c12-mab-collateral": "#278 C12 on MemoryAgentBench's LongMemEval contexts: collateral loss with several questions per session; stopped by its time budget, no verdict; not a reader-scored arm",
    "2026-12-06-278-c12-mab-rerun": "#278 C12 re-run on MemoryAgentBench's LongMemEval contexts only, one tier, budget sized from a pilot: exclusive leak and collateral loss with several questions per session; not a reader-scored arm",
    "2026-11-09-gated-rerank": "#289 X2: retrieval recall/MRR of difficulty-gated rerank arms re-scored from S3's recorded rankings (E130); not a reader-scored arm",
    "2026-11-08-c10-stale-tier": "stale-value rate of consolidation summaries after corrections (#276, C10); not a reader-scored arm",
    "2026-11-08-removal-reaches-tier": "tier leak after delete and forget before and after routing them to the tier, and trunk option costs (#267, #309, E127); not a reader-scored arm",
    "2026-11-08-trunk-forget-safety": "trunk forget-safety: four trunk arms after delete and forget and after a later rebuild, with a diagnosis of E127's narrated check (#267, E128); not a reader-scored arm",
    "2026-11-09-vector-commit-cadence": "vector generations and bytes per write and recall, and ranking parity, before and after the commit-cadence fix (#339, E129); not a reader-scored arm",
    "2026-11-10-longmemeval-embed-pilot": "#289 confirmation and #266 C5 embedding job: box throughput (texts/s per split), byte identity of re-embedded texts, and the full run's outcome; produces vectors, not a reader-scored arm",
    "2026-11-25-c6-summary-survival": "#265 gold-answer survival through each summarising pass; protocol frozen, verbatim pilot only, no result yet; not a reader-scored arm",
    "2026-11-09-erasure-cost": "#317 asynchronous erasure: erase-call latency, purge duration, writer stall during the purge pulse, disk bytes and residue; protocol and laptop smoke only, no measured run yet; not a reader-scored arm",
    "2026-11-09-per-segment-keys-overhead": "#328 per-segment keys overhead against the asynchronous purge and main; protocol only, waits for a prototype; not a reader-scored arm",
}


DEVIATION_HEADING = "## Protocol deviations: judged off the benchmark's pinned hosted judge"
DEVIATION_NOTE = ("These arms were scored by a judge other than the benchmark's own pinned hosted judge (a local "
                  "model, or another hosted snapshot), as the result file's `judge_protocol` records (#318). A number "
                  "here is not comparable with the rows above or with any published-protocol score, and is never "
                  "pooled with them.")


ORACLE_HEADING = "## Controls: LongMemEval oracle split"
ORACLE_NOTE = ("The oracle split (`longmemeval_oracle.json`) holds the same questions with only their evidence sessions "
               "as the haystack. A number on it says how much retrieval difficulty was removed; it is a control, never "
               "a headline, and is never tabulated with or averaged with a LongMemEval-S result (#78).")


def split_controls(cells):
    """(cells on a headline split or none, oracle-split control cells), each in input order (#78)."""
    return [c for c in cells if c.get("split") != "oracle"], [c for c in cells if c.get("split") == "oracle"]


def split_by_protocol(cells):
    """(cells judged under the benchmark's pin, cells that deviate from it), each in input order."""
    return [c for c in cells if not c.get("deviation")], [c for c in cells if c.get("deviation")]


def evidence_page():
    runs = load_campaign_runs()
    cells = manifest_cells() + unmanifested_result_cells()
    attach_floors(cells)
    camp = campaign_cells(runs)
    covered = {c["source"].split("/")[1] for c in cells + camp}
    records = sorted(n for n in os.listdir(RESULTS_DIR)
                     if re.match(r"\d{4}-\d{2}", n) and n not in covered)

    L = ["<!-- GENERATED by benchmark-results/2026-09-sota-campaign/regenerate_table.py --evidence. "
         "Do not edit by hand: CI regenerates this page and fails on any difference. -->", "",
         "# Evidence", "",
         "Every number on this page is computed by `benchmark-results/2026-09-sota-campaign/regenerate_table.py` "
         "from result files committed under `benchmark-results/` and `memory-bench/harness/results/`. "
         "Replicate arms are re-summarised from their raw results through `memory-bench/vps/summarize_replicates.py`; "
         "the committed `summary.json` files are not read. A provenance field the raw files do not carry is "
         f"shown as \"{NOT_RECORDED}\". Every cell here was measured here; no self-reported number from any "
         "other system appears on this page.", "",
         "## Model pins (E110)", "",
         "Cells measured before 2026-10-31 addressed the hosted reader (and, where extraction ran, the "
         "server's fact extractor) by an unpinned alias such as `gpt-4o-mini`. An alias is a pointer the "
         "vendor moves without notice, and those runs did not record what it pointed to, so they cannot be "
         "retro-pinned: a difference between one of them and a later cell is not attributable to the build "
         "alone (E110 in `benchmark-results/EVIDENCE.md` is the measured case). From 2026-10-31 the harness "
         "and the server refuse an alias and the result files record the snapshot the vendor named on every "
         "response. Rows marked **E110** ran before 2026-10-31 or asked for an alias with no response-named "
         "snapshot recorded; compare them with later rows only with that caveat.", "",
         "## Columns", "",
         "- **mean, sd**: the primary metric over completed replicates (sd is the sample standard deviation; "
         "none at n=1). **95% t** is the Student t-interval over replicates where n ≥ 2 and the record "
         "computes one.",
         "- **n**: completed of requested replicates; missing and damaged replicates are named and kept out "
         "of the mean. The 2026-09 campaign recorded no requested count, so its n is the completed runs "
         "archived.",
         "- **prompt**: the harness's prompt setting; a judged arm, which reads with the benchmark's own "
         "prompt, shows the harness mode it recorded instead.",
         "- **benchmark**: the dataset, and for LongMemEval the split it was run on; an oracle-split control "
         "is in its own table.",
         "- **floor**: the no-memory reader-alone arm on the same benchmark, split and metric, with its source; "
         f"\"{NOT_RECORDED}\" where no floor arm has been run.",
         "- **reader**: the snapshot the vendor reported on the responses; where the run did not record it, "
         "the id that was requested.",
         "- **jar**: the first 12 hex digits of the deployed jar's sha256, from the replicate's `deployed.txt` "
         "or manifest. **box**: the box type the replicate manifest records.", ""]

    head = "| arm | benchmark | metric | mean | sd | 95% t | n | floor | prompt | reader | jar | box | dates | E110 | source |"
    sep = "|" + "---|" * 15

    def row(c):
        n = str(c['completed']) if c['requested'] is None else f"{c['completed']} of {c['requested']}"
        if c["missing"]: n += f"; missing: {', '.join(c['missing'])}"
        if c["damaged"]: n += f"; damaged: {', '.join(c['damaged'])}"
        ci = "—" if not c["ci"] else f"[{fmt(c['ci'][0])}, {fmt(c['ci'][1])}]"
        bench = c["competency"] + (f" ({c['split']} split)" if c["split"] else "")
        return (f"| {c['arm']} | {bench} | {c['metric'] or '—'} | {fmt(c['mean'])} | {fmt(c['sd'])} | {ci} | {n} | "
                f"{c['floor']} | {c['prompt']} | {c['reader']} | {c['jar']} | {c['box']} | {c['dates']} | "
                f"{'**E110**' if c['e110'] else ''} | `{c['source']}` |")

    headline, controls = split_controls(cells)
    protocol, deviating = split_by_protocol(headline)
    L += ["## Replicate arms", "",
          "One row per replicate manifest (`replicates*.json`) under `benchmark-results/`, plus single runs a "
          "record's own `regenerate.sh` reads without a manifest.", "", head, sep]
    L += [row(c) for c in sr.require_one_protocol(protocol, "evidence page, replicate arms")]
    if deviating:
        L += ["", DEVIATION_HEADING, "", DEVIATION_NOTE, "",
              head.replace(" | source |", " | judge | pinned judge | source |"), "|" + "---|" * 17]
        L += [row(c).replace(f" | `{c['source']}` |", f" | {c['judge']} | {c['judge_pin']} | `{c['source']}` |")
              for c in sr.require_one_protocol(deviating, "evidence page, protocol deviations")]
    if controls:
        L += ["", ORACLE_HEADING, "", ORACLE_NOTE, "", head, sep]
        L += [row(c) for c in sr.require_one_protocol(controls, "evidence page, oracle-split controls")]
    L += ["", "## The 2026-09 campaign (Conflict Resolution and Accurate Retrieval, MemoryAgentBench)", "",
          "The campaign table `RESULTS.txt`, with the provenance its result files carry. These runs recorded "
          "neither the jar's sha256 nor the box type, and none recorded a response-named reader snapshot. "
          "Arms marked * received 2048 answer tokens, not 10, and are not budget-matched; the gpt-5-mini "
          "benchmark arm is one run of 8 samples (one file per sample), so n is 1.", "", head, sep]
    L += [row(c) for c in sr.require_one_protocol(camp, "evidence page, 2026-09 campaign")]
    L += ["", "## Result sets without a cell on this page", "",
          "Records in `benchmark-results/` that this page does not summarise, and why. A record listed here "
          "carries no number on this page.", ""]
    for name in records:
        L.append(f"- `benchmark-results/{name}`: {UNCOVERED_REASON.get(name, 'no summariser for this record yet')}")
    return "\n".join(L) + "\n"


# --------------------------------------------------------------------------------------------------
# The README's benchmark block (#185)
# --------------------------------------------------------------------------------------------------

README_BEGIN = ("<!-- BEGIN GENERATED benchmarks: benchmark-results/2026-09-sota-campaign/regenerate_table.py "
                "--readme. Do not edit by hand: CI regenerates this block and fails on any difference. -->")
README_END = "<!-- END GENERATED benchmarks -->"

# The rows the README shows: one headline arm per benchmark, by the manifest that holds it. This is a
# selection, not data: every value in a row is computed from that manifest's raw results exactly as
# docs/evidence.md computes it. The label names the benchmark and its protocol in the README's words.
README_ROWS = [
    ("benchmark-results/2026-11-01-w1.2-longmemeval-judged/replicates.json",
     "LongMemEval-S, the benchmark's reading prompt, judged"),
    ("benchmark-results/2026-11-01-w1.3-locomo-judged/replicates.json",
     "LoCoMo-10, categories 1 to 4, judged"),
    ("benchmark-results/2026-11-02-g11-mab-pin-oldest-first/replicates-rank.json",
     "MemoryAgentBench Conflict Resolution, the benchmark's prompt"),
]

# The server's default `vectors` index scored hits on the (1 + cos) / 2 scale until #209 landed on
# this date (#200), so a result measured earlier ran on that route. E120's replay
# (benchmark-results/2026-11-04-index-scale-impact) decides, per recorded result file, what it did.
INDEX_FIX_DATE = "2026-11-04"
INDEX_IMPACT = os.path.join(RESULTS_DIR, "2026-11-04-index-scale-impact", "summary.json")


def manifest_result_files(source):
    """The result files a replicate manifest's directories hold, relative to the repository."""
    path = os.path.join(REPO_ROOT, source)
    base = os.path.dirname(path)
    files = []
    for e in json.load(open(path, encoding="utf-8"))["replicates"]:
        files += [rel(f) for f in sorted(glob.glob(os.path.join(base, e["dir"], "results_*.json")))]
    return files


def index_route_status(cell, files):
    """What E120 decided for these result files, in words; empty for a cell measured after the fix."""
    impact = json.load(open(INDEX_IMPACT, encoding="utf-8"))
    for result in impact["results"].values():
        if set(files) & set(result["recorded"]):
            if result["decision"].startswith("re-run"):
                return (f"measured before the #209 index fix; {result['row']} is listed for re-run "
                        "(E120): provisional")
            return f"measured before the #209 index fix; E120: {result['decision']}"
    if set(files) & {r["file"] for r in impact.get("locomo", [])}:
        return "measured before the #209 index fix; E120 could not replay it: effect undetermined"
    days = re.findall(r"\d{4}-\d{2}-\d{2}", cell["dates"])
    if days and min(days) < INDEX_FIX_DATE:
        return "measured before the #209 index fix; E120 did not replay it: effect undetermined"
    return ""


def readme_block():
    cells = manifest_cells()
    attach_floors(cells)
    by_source = {c["source"]: c for c in cells}
    head = ["| benchmark | metric | with memory | sd | n | no-memory floor | reader | measured | note |",
            "|---|---|---|---|---|---|---|---|---|"]

    def line(source, label):
        c = by_source[source]
        floor = c["floor"].split(" (")[0]
        note = index_route_status(c, manifest_result_files(source))
        if c["e110"]:
            note = "; ".join(x for x in (note, "E110: reader not pinned") if x)
        if c.get("deviation"):
            note = "; ".join(x for x in (f"protocol deviation: judged by {c['judge']}, pin {c['judge_pin']}", note) if x)
        return (f"| {label} | {c['metric']} | {fmt(c['mean'])} | {fmt(c['sd'])} | "
                f"{c['completed']} of {c['requested']} | {floor} | {c['reader']} | {c['dates']} | {note} |")

    rows = [dict(by_source[s], label=label, source=s) for s, label in README_ROWS]
    protocol, deviating = split_by_protocol(rows)
    L = [README_BEGIN, ""] + head
    L += [line(c["source"], c["label"]) for c in sr.require_one_protocol(protocol, "README block")]
    if deviating:
        L += ["", "Protocol deviations: judged by a model other than the benchmark's pinned hosted judge. Not "
                  "comparable with the table above or with published-protocol scores.", ""] + head
        L += [line(c["source"], c["label"]) for c in sr.require_one_protocol(deviating, "README block, deviations")]
    L += ["", "Rows from " + ", ".join(f"[`{s}`]({s})" for s, _ in README_ROWS) + ", in that order.", "", README_END]
    return "\n".join(L)


def readme_with_block(text):
    """README.md with its generated block replaced by a fresh rendering; None when it has no block."""
    begin = text.find(README_BEGIN)
    end = text.find(README_END, begin + 1)
    if begin < 0 or end < 0:
        return None
    return text[:begin] + readme_block() + text[end + len(README_END):]


# --------------------------------------------------------------------------------------------------
# The docs/ guard: measurement numbers belong in generated blocks
# --------------------------------------------------------------------------------------------------

# A measurement-shaped token: a ± interval, a percentage, a millisecond latency, a speed-up factor
# (3.7×, 4.1x), or a decimal score (0.335, 60.8, 1.25, 1.0000). Version strings (0.13.0, 1.17.x,
# Qwen2.5) and section numbers (2.1, §4.3) are excluded by the lookarounds and the digit counts; a
# score that ends a sentence ("earns +0.335.") is not. Code blocks and `code spans` are skipped, and
# so is a line that carries the marker <!-- not a measurement --> for review to see.
MEASUREMENT = re.compile(r"±|(?<![\w.])\d+(?:\.\d+)?\s?(?:%|ms\b|×|x\b)"
                         r"|(?<![\w.§-])(?:0\.\d{1,4}|\d{2,3}\.\d{1,3}|\d\.\d{2,4})(?!\w|\.\w)")
NOT_A_MEASUREMENT = "<!-- not a measurement -->"
# Hand-typed measurement lines allowed in docs/, per file. Every count reached 0 (#63); the file stays
# so a count can only be raised by a reviewed change, and the guard fails when a file exceeds it.
DOCS_BASELINE_FILE = os.path.join(HERE, "docs-hand-typed-baseline.json")
PROJECTION_DOC = os.path.join(REPO_ROOT, "docs", "projection-format.md")
PROJECTION_BEGIN = "<!-- BEGIN GENERATED projection-cost -->"
PROJECTION_END = "<!-- END GENERATED projection-cost -->"


def projection_block_matches(text, table):
    """Only this registered block is exempt; its contents must match the generated table."""
    if text.count(PROJECTION_BEGIN) != 1 or text.count(PROJECTION_END) != 1:
        return False
    start = text.index(PROJECTION_BEGIN) + len(PROJECTION_BEGIN)
    end = text.index(PROJECTION_END)
    return start < end and text[start:end] == "\n\n" + table + "\n"


def measurement_lines(path):
    lines, fenced, generated = [], False, False
    projection = os.path.realpath(path) == os.path.realpath(PROJECTION_DOC)
    projection_generated = False
    with open(path, encoding="utf-8") as source:
        source_lines = source.readlines()
    for i, line in enumerate(source_lines, 1):
        if projection and line.strip() == PROJECTION_BEGIN:
            projection_generated = True
        if projection_generated:
            projection_generated = line.strip() != PROJECTION_END
            continue
        # The README's generated block is checked by regeneration, not by this scan.
        if line.startswith(README_BEGIN):
            generated = True
        if generated:
            generated = not line.startswith(README_END)
            continue
        if line.lstrip().startswith("```"):
            fenced = not fenced
            continue
        if fenced or NOT_A_MEASUREMENT in line:
            continue
        text = re.sub(r"`[^`]*`", "", line)
        if MEASUREMENT.search(text):
            lines.append((i, line.rstrip()))
    return lines


def docs_scan():
    """docs/**/*.md but the generated evidence page, and README.md outside its generated block."""
    found = {}
    paths = sorted(glob.glob(os.path.join(REPO_ROOT, "docs", "**", "*.md"), recursive=True)) + [README]
    for path in paths:
        if os.path.realpath(path) == os.path.realpath(EVIDENCE_PAGE):
            continue
        hits = measurement_lines(path)
        if hits:
            found[rel(path)] = hits
    return found


def check():
    status = 0
    with open(PROJECTION_DOC, encoding="utf-8") as doc:
        projection_text = doc.read()
    with open(os.path.join(RESULTS_DIR, "2026-12-14-index-token-cost", "table.md"),
              encoding="utf-8") as table_file:
        projection_table = table_file.read()
    if not projection_block_matches(projection_text, projection_table):
        status = 1
        print("FAIL: docs/projection-format.md differs from its generated index-cost table. "
              "Run: python3 benchmark-results/2026-12-14-index-token-cost/summarize.py")
    want = evidence_page()
    have = open(EVIDENCE_PAGE, encoding="utf-8").read() if os.path.exists(EVIDENCE_PAGE) else ""
    if have != want:
        status = 1
        print(f"FAIL: {rel(EVIDENCE_PAGE)} differs from its regeneration from benchmark-results/. "
              "Run: python3 benchmark-results/2026-09-sota-campaign/regenerate_table.py --evidence")
        sys.stdout.writelines(difflib.unified_diff(have.splitlines(True), want.splitlines(True),
                                                   "committed", "regenerated"))
    else:
        print(f"ok: {rel(EVIDENCE_PAGE)} matches its regeneration")
    readme = open(README, encoding="utf-8").read()
    fresh = readme_with_block(readme)
    if fresh is None:
        status = 1
        print(f"FAIL: {rel(README)} has no generated benchmark block; it needs both marker lines:\n"
              f"{README_BEGIN}\n{README_END}")
    elif fresh != readme:
        status = 1
        print(f"FAIL: {rel(README)}'s benchmark block differs from its regeneration from benchmark-results/. "
              "Run: python3 benchmark-results/2026-09-sota-campaign/regenerate_table.py --readme")
        sys.stdout.writelines(difflib.unified_diff(readme.splitlines(True), fresh.splitlines(True),
                                                   "committed", "regenerated"))
    else:
        print(f"ok: {rel(README)}'s benchmark block matches its regeneration")
    baseline = json.load(open(DOCS_BASELINE_FILE, encoding="utf-8"))["files"]
    for path, hits in docs_scan().items():
        allowed = baseline.get(path, 0)
        if len(hits) > allowed:
            status = 1
            print(f"FAIL: {path} has {len(hits)} line(s) with measurement-shaped numbers outside a generated "
                  f"page (baseline {allowed}). Generate them from benchmark-results/ instead of typing them:")
            for i, line in hits:
                print(f"  {path}:{i}: {line[:160]}")
        elif len(hits) < allowed:
            print(f"note: {path} is down to {len(hits)} hand-typed measurement line(s) from {allowed}; "
                  f"lower its count in {rel(DOCS_BASELINE_FILE)}")
    return status


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--evidence", action="store_true", help="write docs/evidence.md")
    g.add_argument("--readme", action="store_true", help="rewrite README.md's generated benchmark block")
    g.add_argument("--check", action="store_true",
                   help="fail if docs/evidence.md, README.md's block, docs/ or README.md drift from the rules")
    g.add_argument("--docs-scan", action="store_true",
                   help="list the measurement-shaped lines in docs/ and README.md")
    args = ap.parse_args()
    if args.evidence:
        with open(EVIDENCE_PAGE, "w", encoding="utf-8") as f:
            f.write(evidence_page())
        print(f"wrote {rel(EVIDENCE_PAGE)}")
        return 0
    if args.readme:
        readme = open(README, encoding="utf-8").read()
        fresh = readme_with_block(readme)
        if fresh is None:
            print(f"{rel(README)} has no generated block; add the two marker lines first:\n"
                  f"{README_BEGIN}\n{README_END}")
            return 1
        with open(README, "w", encoding="utf-8") as f:
            f.write(fresh)
        print(f"wrote {rel(README)}'s benchmark block")
        return 0
    if args.check:
        return check()
    if args.docs_scan:
        for path, hits in docs_scan().items():
            print(f"{path}: {len(hits)}")
            for i, line in hits:
                print(f"  {i}: {line[:160]}")
        return 0
    print(campaign_table(load_campaign_runs()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
