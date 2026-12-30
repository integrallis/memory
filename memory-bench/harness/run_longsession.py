#!/usr/bin/env python3
"""The long-session regression arm (W1.5, #10): replay a recorded multi-session conversation turn by
turn through the server's working-memory sessions, then ask the benchmark's question and read the
answer off what the system still holds. Scored against how long ago the evidence was said.

Why. Late-session forgetting is the failure practitioners report and no benchmark here exercises:
users do not restart chats, and a transcript that outgrows the model's window loses its early
turns one way or another. LongMemEval-S supplies published conversations whose evidence turns are
marked (`has_answer`), so every question comes with the distance, in turns, between the evidence
and the end of the conversation. Two arms differ only in the server's session policy:

  raw      MEMORY_SESSION_AUTO_COMPACT=false  the transcript is kept whole and the reader sees its
                                              tail (the newest turns that fit the context limit),
                                              which is what a chat application without memory does
  compact  MEMORY_SESSION_AUTO_COMPACT=true   an append that outgrows the budget promotes the turns
                                              into long-term memory and folds the consumed ones
                                              into the summary; the reader sees the summary, the
                                              raw window, and the top-k memories recalled for the
                                              question (what this library's capture advisor does)

"Compaction fired" is read from /config's session counters before and after each question, never
inferred. The reader, reading prompt and judge are E112's (lme_protocol.json); the history is one
block per source (summary, raw turns, each recalled memory), dated by the session dates.

    python3 run_longsession.py --dataset <longmemeval_s_cleaned.json> --require sessionAutoCompact=true \
        --recall-k 20 --max-questions 100 --shard 1/5
"""

import argparse
import collections
import json
import os
import sys
import time
from datetime import datetime, timezone

import home_paths
import server_auth
import tiktoken

import model_ids
# A hard import: when this was optional, a missing module silently dropped the cost block (#79).
import instruments
import run_longmemeval as lme
import run_memory_bench as bench

PROTOCOL = lme.PROTOCOL
COMPETENCY = "LongMemEval-S-longsession"
BINS = [(0, 50), (51, 100), (101, 200), (201, 400), (401, 10 ** 9)]


def turns_of(entry):
    """Every turn of the conversation in session-date order, with the position of each evidence turn."""
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    order = sorted(range(len(entry["haystack_sessions"])), key=lambda i: lme.parse_date(entry["haystack_dates"][i]) or epoch)
    turns, evidence = [], []
    for s in order:
        for t, turn in enumerate(entry["haystack_sessions"][s]):
            turns.append({"role": turn["role"], "content": turn["content"], "date": entry["haystack_dates"][s], "session": s, "turn": t})
            if turn.get("has_answer"):
                evidence.append(len(turns) - 1)
    return turns, evidence


def bin_of(distance):
    for lo, hi in BINS:
        if lo <= distance <= hi:
            return f"{lo}-{hi if hi < 10 ** 9 else 'inf'}"
    return "?"


class Sessions:
    def __init__(self, base_url):
        self.base_url = base_url
        self.search_ms = []

    NAMESPACE = "longmemeval"  # the tenant the session lives in and the search reads: one value on both paths

    def append(self, session, user_id, role, content, occurred_at):
        r = server_auth.post(f"{self.base_url}/api/v1/sessions/{session}/messages",
                             json={"userId": user_id, "namespace": self.NAMESPACE, "role": role, "content": content, "occurredAt": occurred_at}, timeout=600)
        r.raise_for_status()
        return r.json()["data"]

    def get(self, session, user_id):
        r = server_auth.get(f"{self.base_url}/api/v1/sessions/{session}", params={"userId": user_id, "namespace": self.NAMESPACE}, timeout=120)
        r.raise_for_status()
        return r.json()["data"]

    def delete(self, session, user_id):
        server_auth.delete(f"{self.base_url}/api/v1/sessions/{session}", params={"userId": user_id, "namespace": self.NAMESPACE}, timeout=120)

    def config(self):
        r = server_auth.get(f"{self.base_url}/api/v1/config", timeout=30)
        r.raise_for_status()
        return r.json()["data"]


def history_blocks(blocks, history_format):
    """Session blocks in the benchmark's format: (date, [turns]) in the order given."""
    block = PROTOCOL["reading"]["session_block"]
    text = ""
    for i, (date, chunk) in enumerate(blocks):
        if history_format == "json":
            sess = PROTOCOL["reading"]["json_session_prefix"] + json.dumps(chunk)
        else:
            sess = "".join(PROTOCOL["reading"]["nl_turn_format"].format(t["role"], t["content"].strip()) for t in chunk)
        text += block.format(i + 1, date, sess)
    return text


def metrics(rows):
    """Accuracy by distance bin, overall, per type; compaction and context statistics."""
    by_bin = collections.defaultdict(list)
    by_type = collections.defaultdict(list)
    labels = []
    for r in rows:
        if r.get("label") is None:
            continue
        by_bin[r["distance_bin"]].append(1 if r["label"] else 0)
        by_type[r["question_type"]].append(1 if r["label"] else 0)
        labels.append(1 if r["label"] else 0)
    done = [r for r in rows if r.get("label") is not None]
    return {
        "metric": "judged accuracy (LongMemEval judge) against turns since the last evidence turn",
        "overall": sum(labels) / len(labels) if labels else None, "n": len(labels),
        # a question with no evidence turn is binned "none" and sorts last (it crashed the int() key)
        "by_distance": {b: {"accuracy": sum(v) / len(v), "n": len(v)} for b, v in sorted(
            by_bin.items(), key=lambda kv: (0, int(kv[0].split("-")[0])) if kv[0][0].isdigit() else (1, 0))},
        "per_type": {t: sum(v) / len(v) for t, v in sorted(by_type.items())},
        "compactions_total": sum(r.get("compactions") or 0 for r in done),
        "questions_with_compaction": sum(1 for r in done if (r.get("compactions") or 0) > 0),
        "records_promoted_total": sum(r.get("records_promoted") or 0 for r in done),
        "mean_turns_replayed": (sum(r["turns_replayed"] for r in done) / len(done)) if done else None,
        "mean_history_tokens": (sum(r["history_tokens"] for r in done) / len(done)) if done else None,
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default=os.environ.get("MEMORY_SERVER_URL", "http://localhost:8080"))
    ap.add_argument("--dataset", default=os.environ.get("LME_DATASET", "/root/datasets/longmemeval_s_cleaned.json"))
    ap.add_argument("--download", action="store_true")
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot>; unset, the local "
                         "$MEMORY_BENCH_LOCAL_MODEL or a refusal (#255)")
    ap.add_argument("--judge-model", default=None, type=model_ids.option("--judge-model"),
                    help=f"the judge, named as --model is; LongMemEval's own is openai:{PROTOCOL['judge']['model']}, "
                         "and any other is recorded as a protocol deviation")
    ap.add_argument("--recall-k", type=int, default=20, help="long-term memories recalled for the question (0 = none)")
    ap.add_argument("--reading", choices=["cot", "direct"], default="cot")
    ap.add_argument("--history-format", choices=["json", "nl"], default="json")
    ap.add_argument("--workers", type=int, default=1,
                    help="questions replayed concurrently (each is its own session; the box's embedder pool "
                         "serves them in parallel, and a single session's replay is sequential by nature)")
    ap.add_argument("--subset", type=int, default=0, metavar="N",
                    help="a stratified subset: N questions drawn evenly across the six types with --seed, so "
                         "a replay of every turn of every conversation (245k turns) is not the price of a curve")
    ap.add_argument("--seed", type=int, default=20261102)
    ap.add_argument("--max-questions", type=int, default=None)
    ap.add_argument("--types", default="")
    ap.add_argument("--shard", default=None, metavar="i/n")
    ap.add_argument("--run-tag", default=None)
    ap.add_argument("--require", action="append", metavar="KEY=VALUE")
    ap.add_argument("--output-dir", default="./results")
    ap.add_argument("--checkpoint-every", type=int, default=10)
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model", judge_model="--judge-model")
    judge_protocol = model_ids.protocol_pin(args.judge_model, PROTOCOL["judge"]["model"], "the judge")

    run_tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    gen_length = PROTOCOL["reading"]["gen_length"][args.reading]
    model_max = PROTOCOL["reading"]["model_max_length"].get(args.model, 128000)
    context_limit = model_max - gen_length - 1000
    encoding = tiktoken.get_encoding("o200k_base")

    sessions = Sessions(args.base_url)
    server = sessions.config()
    for req in args.require or []:
        key, _, expected = req.partition("=")
        if str(server.get(key)) != expected:
            raise SystemExit(f"FATAL: arm requires {key}={expected!r} but the server reports {server.get(key)!r}")
    arm = "compact" if str(server.get("sessionAutoCompact")) == "true" else "raw"
    print(f"{COMPETENCY} {arm} arm — reader {args.model}, judge {args.judge_model}, recall-k {args.recall_k}, "
          f"session budget {server.get('sessionMaxTokens')} keep {server.get('sessionKeepRecent')}, tag {run_tag}", flush=True)

    client = bench.MemoryServerClient(args.base_url, COMPETENCY, args.model, max(args.recall_k, 1), "base", max_answer_tokens=gen_length)
    judge = lme.Judge(args.judge_model)
    data, dataset_sha = lme.load_dataset(args.dataset, args.download)
    questions = data
    if args.types:
        keep = {t.strip() for t in args.types.split(",") if t.strip()}
        questions = [q for q in questions if q["question_type"] in keep]
    if args.subset:
        import random
        by_type = collections.defaultdict(list)
        for q in questions:
            by_type[q["question_type"]].append(q)
        rng = random.Random(args.seed)
        per_type = max(1, args.subset // len(by_type))
        chosen = []
        for t in sorted(by_type):
            pool = list(by_type[t])
            rng.shuffle(pool)
            chosen.extend(pool[:per_type])
        questions = sorted(chosen, key=lambda q: q["question_id"])
    if args.shard:
        i, n = (int(x) for x in args.shard.split("/"))
        questions = questions[i - 1::n]
    if args.max_questions:
        questions = questions[: args.max_questions]

    results = {
        "competency": COMPETENCY, "arm": arm, "timestamp": datetime.now(timezone.utc).isoformat(), "run_tag": run_tag,
        "config": home_paths.scrub_values(vars(args)), "server_config": server,
        # How the server builds scopes (#55): sessions are compacted server-side, so no client chunking.
        "construction": bench.construction_record(server_config=server, client_chunking={"unit": "session-turn"}),
        "protocol": {"source": PROTOCOL["source"], "reading": args.reading,
                                                                    "recall_k": args.recall_k, "bins": BINS},
        "dataset": {"path": args.dataset, "sha256": dataset_sha, "file": PROTOCOL["dataset"]["file"], "split": "s"},
        "split": "s", "reader_model": args.model, "judge_model": args.judge_model,
        "reader_models_resolved": {}, "judge_models_resolved": {},
        "models": model_ids.provenance(), "judge_protocol": judge_protocol, "openai_retries": 0, "judge_retries": 0,
        "question_failures": 0, "rows": [], "judged": None,
    }
    os.makedirs(args.output_dir, exist_ok=True)
    partial = os.path.join(args.output_dir, f"partial_{COMPETENCY}_{run_tag}.json")

    def checkpoint():
        results["reader_models_resolved"] = dict(client.response_models)
        results["judge_models_resolved"] = dict(judge.response_models)
        results["openai_retries"] = client.openai_retries
        results["judge_retries"] = judge.retries
        results["judged"] = metrics(results["rows"])
        # Search latency from the rows (one recall per question, compact arm only), reader tokens from
        # the rows, ingestion from the meter (every turn appended to the working-memory session is
        # what this arm stores), and the server's counters once read after the run (#79).
        results["cost"] = instruments.cost_block(
            {"reader": client.usage, "judge": judge.usage},
            {"reader": client.response_models, "judge": judge.response_models},
            [r["search_ms"] for r in results["rows"] if r.get("search_ms") is not None], results["rows"],
            ingest=ingest_meter.as_dict(), server_after=results.get("server_config_after"), excused=excused,
            providers={"reader": client.model.provider, "judge": judge.model.provider})
        with open(partial, "w", encoding="utf-8") as f:
            json.dump(results, f, indent=2, default=str)

    ingest_meter = instruments.IngestMeter("session message")
    results["ingest"] = ingest_meter.as_dict()
    excused = {}
    if arm != "compact" or args.recall_k <= 0:
        excused["search_ms"] = ("this arm never searches: the raw arm reads the transcript tail, and --recall-k 0 "
                                "recalls nothing")

    def one(index, entry):
        qid = entry["question_id"]
        user_id = f"{run_tag}-{qid}"
        session = f"ls-{qid}"
        turns, evidence = turns_of(entry)
        row = {"question_id": qid, "question_type": entry["question_type"], "abstention": "_abs" in qid,
               "question": entry["question"], "answer": entry["answer"], "question_date": entry["question_date"],
               "turns_total": len(turns), "evidence_positions": evidence}
        sent = 0
        t0 = time.time()
        replay_s = None
        try:
            compactions = folded = promoted = 0
            for turn in turns:
                when = lme.parse_date(turn["date"])
                sent += 1
                reply = sessions.append(session, user_id, turn["role"], turn["content"],
                                        when.isoformat().replace("+00:00", "Z") if when else None)
                # per-session counts from the append's own reply (the global counters mix sessions
                # when questions run concurrently; they are the run-level check instead)
                compactions += 1 if reply.get("compacted") else 0
                folded += reply.get("compacted") or 0
                promoted += reply.get("promoted") or 0
            replay_s = time.time() - t0
            ingest_meter.add(sent, replay_s)
            state = sessions.get(session, user_id)
            distance = (len(turns) - 1 - max(evidence)) if evidence else None
            blocks = []
            if state.get("summary"):
                blocks.append(("working memory summary", [{"role": "system", "content": state["summary"]}]))
            raw = [{"role": m["role"], "content": m["content"]} for m in state["messages"]]
            if arm == "raw":
                while raw and len(encoding.encode(json.dumps(raw))) > context_limit - 2000:
                    raw = raw[len(raw) // 10 or 1:]
            if raw:
                blocks.append(("working memory", raw))
            recalled = []
            if args.recall_k > 0 and arm == "compact":
                recalled = client.search(entry["question"], user_id, Sessions.NAMESPACE)[: args.recall_k]
                row["search_ms"] = client.last_search_ms
                for hit in recalled:
                    blocks.append((hit.get("occurredAt") or hit.get("createdAt") or "", [{"role": "memory", "content": hit.get("text", "")}]))
            history = history_blocks(blocks, args.history_format)
            history, history_tokens, truncated = lme.truncate(history, encoding, context_limit)
            prompt = PROTOCOL["reading"]["templates"][args.reading].format(history, entry["question_date"], entry["question"])
            hypothesis = (client._complete([{"role": "user", "content": prompt}]) or "").strip()
            label, judge_text = judge.judge(entry["question_type"], qid, entry["question"], entry["answer"], hypothesis)
            row.update(turns_replayed=len(turns), replay_seconds=round(replay_s, 1), distance=distance,
                       distance_bin=bin_of(distance) if distance is not None else "none",
                       compactions=compactions, messages_folded=folded, records_promoted=promoted,
                       raw_turns_kept=len(raw), summary_present=bool(state.get("summary")), recalled=len(recalled),
                       history_tokens=history_tokens, truncated=truncated,
                       reader_tokens_in=client.usage.last["prompt_tokens"],
                       reader_tokens_out=client.usage.last["completion_tokens"],
                       hypothesis=hypothesis, label=label, judge_response=judge_text)
            print(f"[{index + 1}/{len(questions)}] {qid} {entry['question_type']:26s} {'yes' if label else 'NO '}  "
                  f"turns={len(turns)} dist={distance} compactions={compactions} kept={len(raw)} recalled={len(recalled)} "
                  f"{replay_s:.0f}s", flush=True)
            sessions.delete(session, user_id)
        except Exception as exc:  # noqa: BLE001
            if replay_s is None:
                # the replay itself failed: the append that raised is a rejected store, and the
                # turns sent before it still cost their wall time
                ingest_meter.add(sent, time.time() - t0, 1 if sent else 0)
            row.update(failed=model_ids.redact(exc)[:300], label=None)
            print(f"[{index + 1}/{len(questions)}] {qid} FAILED: {model_ids.redact(exc)[:160]}", flush=True)
        return row

    counters_before = {k: v for k, v in server.items() if k.startswith("session")}
    from concurrent.futures import ThreadPoolExecutor, as_completed
    done = 0
    with ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        futures = [pool.submit(one, i, e) for i, e in enumerate(questions)]
        for future in as_completed(futures):
            row = future.result()
            if row.get("failed"):
                results["question_failures"] += 1
            results["rows"].append(row)
            done += 1
            if done % args.checkpoint_every == 0:
                checkpoint()
    results["rows"].sort(key=lambda r: r["question_id"])
    try:
        results["server_config_after"] = sessions.config()
        after = results["server_config_after"]
        results["session_counters_delta"] = {k: int(after.get(k, 0)) - int(counters_before.get(k, 0))
                                             for k in counters_before if str(counters_before[k]).lstrip("-").isdigit()}
    except Exception as exc:  # noqa: BLE001
        results["server_config_after"] = {"error": model_ids.redact(exc)}
    bench.close_construction_record(results["construction"], results.get("server_config_after"))
    # after the server's counters are read, so the results file's cost block carries them (#79: the
    # block was computed first, with server_after=None, and the counters never reached it)
    checkpoint()
    instruments.warn_unfilled(results["cost"])
    out = os.path.join(args.output_dir, f"results_{COMPETENCY}_{datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')}.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, default=str)
    j = results["judged"]
    print(f"\n{COMPETENCY} {arm}: judged accuracy {100 * j['overall']:.2f} (n={j['n']}); by distance "
          + ", ".join(f"{b}: {100 * v['accuracy']:.1f} (n={v['n']})" for b, v in j["by_distance"].items())
          + f"; compactions {j['compactions_total']} in {j['questions_with_compaction']} questions")
    print(f"saved: {home_paths.display(out)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
