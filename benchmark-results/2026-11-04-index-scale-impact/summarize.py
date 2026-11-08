#!/usr/bin/env python3
"""#210 results, derived from raw/replay.jsonl and the recorded runs' raw files. No number is typed.

    MEMORY_DATASETS=<dir> MEMORY_RESEARCH=<dir> python3 summarize.py   # writes summary.md, summary.json

The harness's id mapping is simulated here exactly as run_longmemeval.py does it (`ingest`,
`history_string`, `hit_keys`): the store answers each turn with an id (pre-#88: the turn's own id
when admitted, the existing record's id for an exact or near duplicate); `id_map[answered] = (s, t)`
in submission order; `text_map.setdefault((sessionId, content), (s, t))`; a hit maps by id first and
by (sessionId, text) only when its id is unknown; each mapped hit is read as its round (turn t and
t + 1). Gold is every turn whose `has_answer` flag is set that appears in a round the reader sees.
"""
import collections, glob, json, math, os, statistics as st, sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.realpath(os.path.join(HERE, "..", ".."))
PROJECTS = os.path.realpath(os.path.join(REPO, ".."))
DATASETS = os.environ.get("MEMORY_DATASETS", os.path.join(PROJECTS, "memory-datasets"))
RESEARCH = os.environ.get("MEMORY_RESEARCH", os.path.join(PROJECTS, "memory-research"))
FILES = {
    "longmemeval-s": os.path.join(DATASETS, "cache", "longmemeval-s.json"),
    "longmemeval-oracle": os.path.join(RESEARCH, "reference_repos", "graphiti", "tests", "evals", "data",
                                       "longmemeval_data", "longmemeval_oracle.json"),
}
RECORDED = {
    # dataset -> (EVIDENCE row, result files of the recorded arm)
    "longmemeval-s": ("E112", sorted(glob.glob(os.path.join(
        REPO, "benchmark-results", "2026-11-01-w1.2-longmemeval-judged", "raw", "r*-cpx62", "results_*.json")))),
    "longmemeval-oracle": ("E115", sorted(glob.glob(os.path.join(
        REPO, "benchmark-results", "2026-11-02-g12-oracle-split-control", "raw", "local-mac", "results_*.json")))),
}
LOCOMO = sorted(glob.glob(os.path.join(
    REPO, "benchmark-results", "2026-11-01-w1.3-locomo-judged", "raw", "judged-r*-cpx62", "results_*.json")))
BAND = (0.80, 0.90)


def rel(p):
    return os.path.relpath(p, REPO)


def shown(p):
    """A dataset path as recorded in summary.json: relative to its named root, never to a home
    directory (#197), so the record is the same on every machine that regenerates it."""
    for root, name in ((DATASETS, "<datasets>"), (RESEARCH, "<research>")):
        if os.path.commonpath([os.path.abspath(p), os.path.abspath(root)]) == os.path.abspath(root):
            return name + "/" + os.path.relpath(p, root)
    return rel(p)


def turn_of(memory_id):
    s, t = memory_id[1:].split("-")
    return int(s), int(t)


def simulate(entry, arm):
    """The harness's view of one arm: id_map, text_map, the mapped hits and the gold the reader sees."""
    sessions, ids = entry["haystack_sessions"], entry["haystack_session_ids"]
    id_map, text_map = {}, {}
    for d in arm["decisions"]:
        s, t = turn_of(d["id"])
        content = sessions[s][t]["content"].strip()
        text_map.setdefault((ids[s], content), (s, t))
        answered = d["id"] if d["kind"] == "admitted" else d["existing"]
        id_map[answered] = (s, t)
    mapped, by_text, wrong = [], 0, 0
    for h in arm["hits"]:
        key = id_map.get(h)
        if key is None:
            s, t = turn_of(h)
            key = text_map.get((ids[s], sessions[s][t]["content"].strip()))
            by_text += 1
        mapped.append(key)
        wrong += key != turn_of(h)
    gold = set()
    for s, t in mapped:
        for u in (t, t + 1):
            if u < len(sessions[s]) and sessions[s][u].get("has_answer"):
                gold.add((s, u))
    repointed_gold = sum(1 for g, key in id_map.items()
                         if key != turn_of(g) and sessions[turn_of(g)[0]][turn_of(g)[1]].get("has_answer"))
    return {"stored_ids": len(id_map), "mapped": mapped, "by_text": by_text, "wrong": wrong, "gold": gold,
            "repointed_gold": repointed_gold}


def load(path):
    return json.load(open(path, encoding="utf-8"))


def recorded_rows(files):
    reps = []
    for f in files:
        d = load(f)
        reps.append({"file": rel(f), "overall": d["judged"]["overall"], "n": d["judged"]["n"],
                     "rows": {r["question_id"]: r for r in d["rows"]}})
    return reps


def mae(pairs):
    return sum(abs(a - b) for a, b in pairs) / len(pairs) if pairs else None


def dataset_summary(name, replay):
    data = load(FILES[name])
    by_id = {e["question_id"]: e for e in data}
    row_id, files = RECORDED[name]
    reps = recorded_rows(files)
    questions = [q for q in replay if q["dataset"] == name]
    done = [q for q in questions if q["replayed"]]
    out = {"dataset": name, "file": shown(FILES[name]), "row": row_id, "questions": len(questions),
           "replayed": len(done), "not_replayed": len(questions) - len(done),
           "recorded": [r["file"] for r in reps]}
    c = collections.Counter()
    best_hist = collections.Counter()
    affected, ctx_changed, dedup_only, floor_only = [], 0, 0, 0
    val = {"bug": [], "fix": []}
    val_by_text = {"bug": [], "fix": []}
    excluded_failures = 0
    hitkeys = {"bug": 0, "fix": 0, "compared": 0}
    for q in done:
        entry = by_id[q["question_id"]]
        bug, fix = q["bug"], q["fix"]
        if bug["segment"] != fix["segment"] or sorted(d["id"] for d in bug["decisions"]) != sorted(d["id"] for d in fix["decisions"]):
            raise SystemExit(f"arms stored different records for {q['question_id']}")
        c["stored"] += bug["segment"]
        for db, df in zip(bug["decisions"], fix["decisions"]):
            c[f"bug_{db['kind']}"] += 1
            c[f"fix_{df['kind']}"] += 1
            if db["kind"] == "near" and df["kind"] == "admitted":
                c["reclassified"] += 1
                s, t = turn_of(db["id"])
                c["reclassified_gold_candidate"] += bool(entry["haystack_sessions"][s][t].get("has_answer"))
                ns, nt = turn_of(db["existing"])
                c["reclassified_gold_neighbour"] += bool(entry["haystack_sessions"][ns][nt].get("has_answer"))
                if not BAND[0] - 1e-6 <= db["similarity"] * 2 - 1 < BAND[1] + 1e-6:
                    c["reclassified_outside_band"] += 1
            if db["kind"] == "admitted" and df["kind"] == "near":
                c["reclassified_reverse"] += 1
            if db.get("best") is not None:
                best_hist[min(9, max(0, int(db["best"] * 10)))] += 1
        c["semantic_changed"] += bug["semantic_kept"] != fix["semantic_kept"]
        c["semantic_nonpositive_queries"] += fix["semantic_nonpositive"] > 0
        c["topk_changed"] += bug["hits"] != fix["hits"]
        sb, sf = simulate(entry, bug), simulate(entry, fix)
        s_dedup = simulate(entry, {"decisions": bug["decisions"], "hits": fix["hits"]})
        s_floor = simulate(entry, {"decisions": fix["decisions"], "hits": bug["hits"]})
        c["repointed_gold_bug"] += sb["repointed_gold"]
        c["repointed_gold_fix"] += sf["repointed_gold"]
        c["wrong_hits_bug"] += sb["wrong"]
        c["wrong_hits_fix"] += sf["wrong"]
        c["hits"] += len(bug["hits"])
        ctx_changed += collections.Counter(sb["mapped"]) != collections.Counter(sf["mapped"])
        dedup_only += s_dedup["gold"] != sf["gold"]
        floor_only += s_floor["gold"] != sf["gold"]
        if sb["gold"] != sf["gold"]:
            affected.append({"question_id": q["question_id"], "question_type": entry["question_type"],
                             "gold_lost_under_bug": len(sf["gold"] - sb["gold"]),
                             "gold_gained_under_bug": len(sb["gold"] - sf["gold"]),
                             "gold_in_context_bug": len(sb["gold"]), "gold_in_context_fix": len(sf["gold"])})
        for r in reps:
            row = r["rows"].get(q["question_id"])
            if row is None or "stored_ids" not in row:
                continue
            if row.get("store_failures"):
                excluded_failures += 1
                continue
            if row.get("turns_stored") != q["turns"]:
                raise SystemExit(f"turn count differs from the recorded run for {q['question_id']}: "
                                 f"{q['turns']} vs {row.get('turns_stored')}")
            for arm, sim in (("bug", sb), ("fix", sf)):
                val[arm].append((sim["stored_ids"], row["stored_ids"]))
                val_by_text[arm].append((sim["by_text"], row.get("mapped_by_text", 0)))
            if "hit_keys" in row:
                hitkeys["compared"] += 1
                rec = collections.Counter(tuple(k) for k in row["hit_keys"] if k is not None)
                for arm, sim in (("bug", sb), ("fix", sf)):
                    hitkeys[arm] += collections.Counter(sim["mapped"]) == rec
    out.update(counts=dict(c), best_cosine_histogram={f"[{b / 10:.1f},{(b + 1) / 10:.1f})": n
                                                      for b, n in sorted(best_hist.items())},
               context_changed=ctx_changed, gold_changed=len(affected), gold_changed_dedup_only=dedup_only,
               gold_changed_floor_only=floor_only, affected=affected,
               gold_lost_questions=sum(a["gold_lost_under_bug"] > 0 for a in affected),
               gold_gained_questions=sum(a["gold_gained_under_bug"] > 0 for a in affected),
               all_gold_lost_questions=sum(a["gold_in_context_bug"] == 0 < a["gold_in_context_fix"] for a in affected))
    out["validation"] = {
        "pairs": len(val["bug"]), "excluded_store_failures": excluded_failures,
        "stored_ids_mae_bug": mae(val["bug"]), "stored_ids_mae_fix": mae(val["fix"]),
        "stored_ids_exact_bug": sum(a == b for a, b in val["bug"]),
        "stored_ids_exact_fix": sum(a == b for a, b in val["fix"]),
        "mapped_by_text_mae_bug": mae(val_by_text["bug"]), "mapped_by_text_mae_fix": mae(val_by_text["fix"]),
        "hit_keys_compared": hitkeys["compared"], "hit_keys_identical_bug": hitkeys["bug"],
        "hit_keys_identical_fix": hitkeys["fix"],
    }
    v = out["validation"]
    out["validated"] = v["pairs"] > 0 and v["stored_ids_mae_bug"] < v["stored_ids_mae_fix"]
    scores = [100 * r["overall"] for r in reps]
    out["recorded_scores"] = scores
    out["arm_questions"] = reps[0]["n"] if reps else None
    return out


def decide(results):
    e112 = results["longmemeval-s"]["recorded_scores"]
    sd = st.stdev(e112) if len(e112) > 1 else None
    for r in results.values():
        r["sd_compared"] = sd
        r["sd_source"] = "E112 replicates (n=%d)" % len(e112)
        n_arm, q = r["arm_questions"], r["gold_changed"]
        r["B_replayed"] = 100 * q / r["replayed"] if r["replayed"] else None
        r["B_arm_measured_part"] = 100 * q / n_arm if n_arm else None
        if not r["validated"]:
            r["decision"] = "replay failed validation: no count used"
        elif r["B_arm_measured_part"] > sd:
            r["decision"] = "re-run: the replayed questions alone could move the headline beyond its sd"
        elif r["not_replayed"]:
            r["decision"] = ("null on the replayed questions; the remaining questions were not replayed, "
                             "so the arm as a whole is undetermined beyond them")
        else:
            r["decision"] = "null"


def locomo_symptom():
    out = []
    for f in LOCOMO:
        d = load(f)
        rows = [r for r in d["rows"] if r.get("context_dia_ids")]
        dup = sum(1 for r in rows if len(r["context_dia_ids"]) != len(set(r["context_dia_ids"])))
        out.append({"file": rel(f), "rows": len(rows), "contexts_with_a_repeated_turn": dup,
                    "mapped_by_text": sum(r.get("mapped_by_text", 0) for r in rows),
                    "context_lines": sum(len(r["context_dia_ids"]) for r in rows),
                    "judged_overall": 100 * d["judged"]["overall"]})
    return out


def fmt(x, d=2):
    if x is None:
        return "—"
    return f"{x:.{d}f}" if isinstance(x, float) else str(x)


def render(results, loc):
    L = ["<!-- GENERATED by summarize.py from raw/replay.jsonl and the recorded runs. Do not edit by hand. -->", "",
         "# #210 results", ""]
    L += ["## Dedup replay (admission, both arms)", "",
          "| dataset | row | questions | replayed | stored memories | near dup (bug) | near dup (fix) | reclassified | share of stored | reclassified, candidate gold | reclassified, neighbour gold | reverse |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in results.values():
        c = r["counts"]
        L.append(f"| {r['dataset']} | {r['row']} | {r['questions']} | {r['replayed']} | {c.get('stored', 0)} | "
                 f"{c.get('bug_near', 0)} | {c.get('fix_near', 0)} | {c.get('reclassified', 0)} | "
                 f"{fmt(100 * c.get('reclassified', 0) / c['stored'] if c.get('stored') else None)} % | "
                 f"{c.get('reclassified_gold_candidate', 0)} | {c.get('reclassified_gold_neighbour', 0)} | "
                 f"{c.get('reclassified_reverse', 0)} |")
    L += ["", "Every reclassified memory is stored in both arms; the decision label is what differs. "
          "`reverse` counts memories near-duplicate under the fix but not under the bug (expected 0).", ""]
    L += ["## Validation against the recorded runs", "",
          "| dataset | question-replicate pairs | excluded (store failures) | stored_ids MAE, bug arm | stored_ids MAE, fix arm | exact, bug | exact, fix | mapped_by_text MAE, bug | mapped_by_text MAE, fix | hit_keys compared | identical, bug | identical, fix | validated |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in results.values():
        v = r["validation"]
        L.append(f"| {r['dataset']} | {v['pairs']} | {v['excluded_store_failures']} | {fmt(v['stored_ids_mae_bug'])} | "
                 f"{fmt(v['stored_ids_mae_fix'])} | {v['stored_ids_exact_bug']} | {v['stored_ids_exact_fix']} | "
                 f"{fmt(v['mapped_by_text_mae_bug'])} | {fmt(v['mapped_by_text_mae_fix'])} | {v['hit_keys_compared']} | "
                 f"{v['hit_keys_identical_bug']} | {v['hit_keys_identical_fix']} | {'yes' if r['validated'] else 'no'} |")
    L += ["", "## Candidate impact (recall floor) and what the reader sees", "",
          "| dataset | queries with a stored memory at raw cosine ≤ 0 in the top 200 | semantic candidate set changed | fused top-50 changed | hits mapped to the wrong turn, bug | same, fix | gold turns re-pointed, bug | same, fix | context changed | gold in context changed | of which by dedup labels alone | by the floor alone |",
          "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in results.values():
        c = r["counts"]
        L.append(f"| {r['dataset']} | {c.get('semantic_nonpositive_queries', 0)} | {c.get('semantic_changed', 0)} | "
                 f"{c.get('topk_changed', 0)} | {c.get('wrong_hits_bug', 0)} of {c.get('hits', 0)} | "
                 f"{c.get('wrong_hits_fix', 0)} | {c.get('repointed_gold_bug', 0)} | {c.get('repointed_gold_fix', 0)} | "
                 f"{r['context_changed']} | {r['gold_changed']} | {r['gold_changed_dedup_only']} | {r['gold_changed_floor_only']} |")
    L += ["", "Direction, over the questions whose gold in context changed: the bug lost gold the fix shows, "
          "gained gold the fix does not show (a re-pointed id can do either), or lost every gold turn the fix shows.", "",
          "| dataset | gold changed | bug lost gold | bug gained gold | bug lost all gold |", "|---|---|---|---|---|"]
    for r in results.values():
        L.append(f"| {r['dataset']} | {r['gold_changed']} | {r['gold_lost_questions']} | {r['gold_gained_questions']} | "
                 f"{r['all_gold_lost_questions']} |")
    L += ["", "## Decision", "",
          "| dataset | row | recorded scores | sd compared | questions in arm | replayed | gold changed | B over replayed | B, measured part of the arm | decision |",
          "|---|---|---|---|---|---|---|---|---|---|"]
    for r in results.values():
        L.append(f"| {r['dataset']} | {r['row']} | {', '.join(fmt(s) for s in r['recorded_scores'])} | "
                 f"{fmt(r['sd_compared'])} ({r['sd_source']}) | {r['arm_questions']} | {r['replayed']} | {r['gold_changed']} | "
                 f"{fmt(r['B_replayed'])} | {fmt(r['B_arm_measured_part'])} | {r['decision']} |")
    L += ["", "## Best raw cosine at admission (bug arm, both datasets)", "",
          "| dataset | " + " | ".join(f"[{b / 10:.1f},{(b + 1) / 10:.1f})" for b in range(10)) + " |",
          "|---|" + "---|" * 10]
    for r in results.values():
        h = r["best_cosine_histogram"]
        L.append(f"| {r['dataset']} | " + " | ".join(str(h.get(f"[{b / 10:.1f},{(b + 1) / 10:.1f})", 0)) for b in range(10)) + " |")
    L += ["", "## LoCoMo-10 (E113): not replayed; the recorded symptom", "",
          "No embedding cache holds LoCoMo's turns, so no replay. What the raw rows record: contexts in which the "
          "harness mapped two hits to the same dialogue turn, the visible trace of a store answer naming another "
          "turn's id. Under the bug that can come from a near duplicate in either band or an exact duplicate; the "
          "rows cannot separate them.", "",
          "| replicate | rows | contexts with a repeated turn | hits mapped by text | context lines | judged overall |",
          "|---|---|---|---|---|---|"]
    for x in loc:
        L.append(f"| `{x['file']}` | {x['rows']} | {x['contexts_with_a_repeated_turn']} | {x['mapped_by_text']} | "
                 f"{x['context_lines']} | {fmt(x['judged_overall'])} |")
    return "\n".join(L) + "\n"


def main():
    replay = [json.loads(line) for line in open(os.path.join(HERE, "raw", "replay.jsonl"), encoding="utf-8")]
    results = {name: dataset_summary(name, replay) for name in FILES}
    decide(results)
    loc = locomo_symptom()
    json.dump({"results": results, "locomo": loc}, open(os.path.join(HERE, "summary.json"), "w", encoding="utf-8"),
              indent=1, default=list)
    md = render(results, loc)
    open(os.path.join(HERE, "summary.md"), "w", encoding="utf-8").write(md)
    print(md)
    return 0


if __name__ == "__main__":
    sys.exit(main())
