#!/usr/bin/env python3
"""BEAM under our protocol (W1.11, #82): long conversations (100K to 10M tokens) ingested into the
memory server, ten question types answered from the top-k memories with BEAM's own answer prompt,
judged per rubric nugget with BEAM's own judge prompt, scored as the mem0 suite scores
(beam_scoring.py, parity proven by check_beam_scoring.py on the suite's committed artefacts).

Protocol: beam_protocol.json (built from the suite at a pinned commit by beam_protocol.py). The data
is CC BY-SA 4.0 and is downloaded at run time from the Hub at the pinned revision; a result keeps
question ids, answers, nugget scores and verdicts, never the chat text.

What differs from the vendor's own runs, recorded in every result: the reader and judge are our
pinned snapshots (gpt-4o-mini-2024-07-18 / gpt-4o-2024-08-06), not gpt-5 for both; the memory unit
is this server's (one record per user+assistant exchange by default, as the suite feeds the
exchange as one add call; --unit turn stores each message) with no fact extraction unless the arm
switches it on; the budget is --retrieve-num memories with --cutoffs read from one retrieval.

    python3 run_beam.py --split 100K --retrieve-num 50 --cutoffs 10,20,50 [--floor] [--max-conversations N]
"""

import argparse
import collections
import json
import os
import re
import sys
import time
from datetime import datetime, timezone

import home_paths
import server_auth
import tiktoken

import beam_scoring
import model_ids
import run_memory_bench as bench
# A hard import: when this was optional, a missing module silently dropped the cost block (#79).
import instruments

HERE = os.path.dirname(os.path.abspath(__file__))
PROTOCOL = json.load(open(os.path.join(HERE, "beam_protocol.json"), encoding="utf-8"))
COMPETENCY = "BEAM"


# ----------------------------------------------------------------------------- data
def load_split(split, cache_dir):
    """The split's conversations from the Hub at the pinned revision, cached under cache_dir."""
    from huggingface_hub import hf_hub_download
    import pyarrow.parquet as pq
    spec = PROTOCOL["dataset"]["splits"][split]
    files = spec.get("files") or [spec["file"]]
    rows = []
    for f in files:
        path = hf_hub_download(spec["repo"], f, repo_type="dataset", revision=spec["revision"], cache_dir=cache_dir)
        rows.extend(pq.read_table(path).to_pylist())
    return rows, spec


def parse_anchor(text):
    """'March-15-2024' as the data writes it; None when absent or unparsable."""
    if not text:
        return None
    for fmt in ("%B-%d-%Y", "%b-%d-%Y", "%Y-%m-%d"):
        try:
            return datetime.strptime(text, fmt).replace(tzinfo=timezone.utc)
        except ValueError:
            continue
    return None


def turns_of(conversation):
    """Every message in order with its anchor carried forward within the session, as (session, i, role, content, when)."""
    out = []
    for s, session in enumerate(conversation["chat"]):
        when = None
        for i, m in enumerate(session):
            when = parse_anchor(m.get("time_anchor")) or when
            out.append({"session": s, "i": i, "role": m["role"], "content": m["content"] or "", "when": when})
    return out


def units_of(turns, unit):
    """The memory units: `pair` joins each user turn with the assistant turn that follows it (the
    suite adds the exchange as one call); `turn` is one unit per message."""
    if unit == "turn":
        return [{"text": f"{t['role']}: {t['content']}", "when": t["when"], "session": t["session"]} for t in turns if t["content"].strip()]
    units, pending = [], None
    for t in turns:
        if t["role"] == "user":
            if pending:
                units.append(pending)
            pending = {"text": f"user: {t['content']}", "when": t["when"], "session": t["session"]}
        else:
            if pending:
                pending["text"] += f"\nassistant: {t['content']}"
                units.append(pending)
                pending = None
            else:
                units.append({"text": f"assistant: {t['content']}", "when": t["when"], "session": t["session"]})
    if pending:
        units.append(pending)
    return units


def questions_of(conversation):
    """The probing questions, every type, with their rubric nuggets (the suite's extract_probing_questions)."""
    raw = conversation["probing_questions"]
    if isinstance(raw, str):
        try:
            raw = json.loads(raw)
        except ValueError:
            import ast
            raw = ast.literal_eval(raw)
    out = []
    for qtype, items in raw.items():
        for i, q in enumerate(items):
            rubric = q.get("rubric")
            if isinstance(rubric, dict):
                rubric = [n.get("description", n) if isinstance(n, dict) else n for n in rubric.get("nuggets", [])]
            out.append({"question_type": qtype, "question": q["question"], "ideal_response": q.get("ideal_response"),
                        "rubric": [str(n) for n in (rubric or [])], "difficulty": q.get("difficulty"), "index": i})
    return out


# ----------------------------------------------------------------------------- prompts (ported from the suite's builders)
def answer_prompt(question, memories):
    """get_beam_answer_generation_prompt: memories oldest first, '[date] text' lines, the suite's template."""
    ordered = sorted(memories, key=lambda m: m.get("created_at") or "")
    if not ordered:
        text = "(No memories available)"
    else:
        lines = []
        for i, m in enumerate(ordered, 1):
            date = (m.get("created_at") or "")[:10]
            lines.append(f"{i}. [{date}] {m['memory']}" if date else f"{i}. {m['memory']}")
        text = "\n".join(lines)
    return PROTOCOL["answer_prompt"].format(question=question, memories=text)


def nugget_prompt(question, nugget, response):
    """get_beam_nugget_judge_prompt, rebuilt from its source in beam_protocol.json."""
    src = PROTOCOL["prompt_functions"]["get_beam_nugget_judge_prompt"]
    body = src[src.index('return f"""') + len('return f"""'):]
    body = body[: body.rindex('"""')]
    return (body.replace("{question}", question).replace("{llm_response}", response).replace("{nugget}", nugget)
            .replace("{{", "{").replace("}}", "}"))


def extraction_prompt(response):
    src = PROTOCOL["prompt_functions"]["get_beam_fact_extraction_prompt"]
    body = src[src.index('return f"""') + len('return f"""'):]
    body = body[: body.rindex('"""')]
    return body.replace("{response}", response).replace("{{", "{").replace("}}", "}")


def alignment_prompt(event, rubric):
    src = PROTOCOL["prompt_functions"]["get_beam_event_alignment_prompt"]
    body = src[src.index('return f"""') + len('return f"""'):]
    body = body[: body.rindex('"""')]
    events_list = "\n".join(f"{i}. {e}" for i, e in enumerate(rubric))
    return body.replace("{extracted_event}", event).replace("{events_list}", events_list).replace("{{", "{").replace("}}", "}")


# ----------------------------------------------------------------------------- judge
class NuggetJudge:
    def __init__(self, model):
        self.model = model_ids.ref(model, "--judge-model")
        self.client = model_ids.client(self.model, timeout=bench.OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.response_models = collections.Counter()
        self.retries = 0
        self.usage = instruments.Usage()

    def _json(self, prompt, system=None):
        messages = ([{"role": "system", "content": system}] if system else []) + [{"role": "user", "content": prompt}]
        for attempt in range(bench.OPENAI_ATTEMPTS):
            try:
                response = self.client.chat.completions.create(model=self.model, messages=messages, temperature=0, max_tokens=300)
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                self.usage.add(response)
                text = (response.choices[0].message.content or "").strip()
                m = re.search(r"\{.*\}|\[.*\]", text, re.S)
                return json.loads(m.group(0)) if m else None, text
            except Exception as exc:  # noqa: BLE001
                self.retries += 1
                if attempt == bench.OPENAI_ATTEMPTS - 1:
                    raise
                time.sleep(2 ** attempt)
        raise RuntimeError("unreachable")

    def nugget(self, question, nugget, response):
        parsed, raw = self._json(nugget_prompt(question, nugget, response), PROTOCOL["judge_system_prompt"])
        try:
            score = beam_scoring.clamp_nugget_score(float((parsed or {}).get("score", 0.0)))
        except (TypeError, ValueError):
            score = 0.0
        return score, raw

    def event_ordering(self, response, rubric):
        """The suite's compute_event_ordering_score: extract events, align each to a rubric index, Kendall tau-b."""
        parsed, _ = self._json(extraction_prompt(response))
        events = [str(e) for e in parsed] if isinstance(parsed, list) else []
        if not events or not rubric:
            return 0.0, events, []
        indices = []
        for event in events:
            aligned, _ = self._json(alignment_prompt(event, rubric))
            try:
                idx = int((aligned or {}).get("index", -1))
            except (TypeError, ValueError):
                idx = -1
            if 0 <= idx < len(rubric) and idx not in indices:
                indices.append(idx)
        tau = beam_scoring.compute_kendall_tau_b(indices, list(range(len(rubric))))
        return max(0.0, (tau + 1) / 2), events, indices  # the suite maps tau in [-1, 1] onto [0, 1]


# ----------------------------------------------------------------------------- main
def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default=os.environ.get("MEMORY_SERVER_URL", "http://localhost:8080"))
    ap.add_argument("--split", choices=list(PROTOCOL["dataset"]["splits"]), default="100K")
    ap.add_argument("--cache-dir", default=os.environ.get("BEAM_CACHE", "/root/datasets/beam"))
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot>; unset, the local "
                         "$MEMORY_BENCH_LOCAL_MODEL or a refusal (#255). The campaign's arms read with "
                         "openai:gpt-4o-mini-2024-07-18")
    ap.add_argument("--judge-model", default=None, type=model_ids.option("--judge-model"),
                    help="the judge, named as --model is. The campaign's arms judge with openai:gpt-4o-2024-08-06; "
                         "the vendor's suite used gpt-5 for both")
    ap.add_argument("--unit", choices=["pair", "turn"], default="pair")
    ap.add_argument("--retrieve-num", type=int, default=50)
    ap.add_argument("--cutoffs", default="", metavar="K,K,...")
    ap.add_argument("--max-answer-tokens", type=int, default=1024)
    ap.add_argument("--floor", action="store_true", help="the reader with no memories")
    ap.add_argument("--max-conversations", type=int, default=None)
    ap.add_argument("--max-questions", type=int, default=None, help="per conversation")
    ap.add_argument("--store-workers", type=int, default=4)
    ap.add_argument("--run-tag", default=None)
    ap.add_argument("--require", action="append", metavar="KEY=VALUE")
    ap.add_argument("--output-dir", default="./results")
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model", judge_model="--judge-model")
    run_tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    cutoffs = sorted({int(c) for c in args.cutoffs.split(",") if c.strip()} | {args.retrieve_num})
    arm = "floor" if args.floor else "judged"
    client = bench.MemoryServerClient(args.base_url, COMPETENCY, args.model, max(cutoffs), "base", max_answer_tokens=args.max_answer_tokens)
    server = client.config() if not args.floor else {}
    for req in args.require or []:
        key, _, expected = req.partition("=")
        if str(server.get(key)) != expected:
            raise SystemExit(f"FATAL: arm requires {key}={expected!r} but the server reports {server.get(key)!r}")
    judge = NuggetJudge(args.judge_model)
    rows, spec = load_split(args.split, args.cache_dir)
    if args.max_conversations:
        rows = rows[: args.max_conversations]
    print(f"BEAM {args.split} {arm} arm — {len(rows)} conversations, unit {args.unit}, k {args.retrieve_num} (cutoffs {cutoffs}), "
          f"reader {args.model}, judge {args.judge_model}, tag {run_tag}", flush=True)
    results = {"competency": COMPETENCY, "arm": arm, "split": args.split, "timestamp": datetime.now(timezone.utc).isoformat(), "run_tag": run_tag,
               "config": home_paths.scrub_values(vars(args)), "server_config": server,
               # How the server builds scopes (#55); a floor run has no server and records no-server.
               "construction": bench.construction_record(server_config=server, client_chunking={"unit": args.unit}),
               "protocol": {"source": PROTOCOL["source"], "unit": args.unit, "cutoffs": cutoffs,
               "deviation_from_vendor": "reader/judge are our pinned snapshots, not gpt-5; memory unit is this server's; no fact extraction unless the arm says so"},
               "dataset": {"split": args.split, "repo": spec["repo"], "revision": spec["revision"], "license": PROTOCOL["dataset"]["license"]},
               "reader_model": args.model, "judge_model": args.judge_model, "reader_models_resolved": {}, "judge_models_resolved": {},
               "models": model_ids.provenance(),
               "openai_retries": 0, "judge_retries": 0, "question_failures": 0, "evaluations": [], "ingest": {}, "metrics_by_cutoff": None}
    os.makedirs(args.output_dir, exist_ok=True)
    partial = os.path.join(args.output_dir, f"partial_{COMPETENCY}_{run_tag}.json")

    def checkpoint():
        results["reader_models_resolved"] = dict(client.response_models)
        results["judge_models_resolved"] = dict(judge.response_models)
        results["openai_retries"] = client.openai_retries
        results["judge_retries"] = judge.retries
        results["metrics_by_cutoff"] = {f"top_{c}": beam_scoring.compute_overall_metrics(results["evaluations"], "question_type", cutoffs=[f"top_{c}"]) for c in cutoffs}
        # One search per question (client.search_ms), reader tokens from the evaluations at the arm's
        # own k, the meter's ingestion, and the server's counters once read after the run (#79).
        results["cost"] = instruments.cost_block(
            {"reader": client.usage, "judge": judge.usage}, {"reader": client.response_models, "judge": judge.response_models},
            client.search_ms, results["evaluations"], ingest=ingest_meter.as_dict(),
            server_after=results.get("server_config_after"), excused=instruments.runner_excused(args.floor, False),
            providers={"reader": client.model.provider, "judge": judge.model.provider})
        with open(partial, "w", encoding="utf-8") as f:
            json.dump(results, f, indent=2, default=str)

    # BEAM stores units (an exchange pair, or one message with --unit turn), so that is the meter's unit.
    ingest_meter = instruments.IngestMeter(args.unit)
    results["ingest"] = ingest_meter.as_dict()
    for ci, conversation in enumerate(rows):
        cid = str(conversation.get("conversation_id", ci))
        user_id = f"{run_tag}-{args.split}-{cid}"
        units = units_of(turns_of(conversation), args.unit)
        if not args.floor:
            t0 = time.time()
            from concurrent.futures import ThreadPoolExecutor
            def store(u):
                try:
                    bench_store(client, u, user_id)
                    return 0
                except Exception:  # noqa: BLE001
                    return 1
            with ThreadPoolExecutor(max_workers=args.store_workers) as pool:
                failures = sum(pool.map(store, units))
            ingest_meter.add(len(units), time.time() - t0, failures)
            results["ingest"] = ingest_meter.as_dict()
            print(f"conversation {ci + 1}/{len(rows)} ({cid}): {len(units) - failures}/{len(units)} units stored "
                  f"in {time.time() - t0:.0f}s", flush=True)
        qs = questions_of(conversation)
        if args.max_questions:
            qs = qs[: args.max_questions]
        for q in qs:
            qid = f"{args.split}_{cid}_{q['question_type']}_{q['index']}"
            ev = {"question_id": qid, "chat_size": args.split, "conversation_idx": ci, "question_type": q["question_type"], "difficulty": q["difficulty"],
                  "question": q["question"], "rubric": q["rubric"], "cutoff_results": {}}
            try:
                hits = [] if args.floor else client.search(q["question"], user_id, "beam")
                memories = [{"memory": h.get("text", ""), "created_at": h.get("occurredAt") or h.get("createdAt") or ""} for h in hits]
                for c in cutoffs:
                    answer = (client._complete([{"role": "user", "content": answer_prompt(q["question"], memories[:c])}]) or "").strip()
                    if c == args.retrieve_num:
                        # the arm's budget: the reader's prompt tokens at its own k
                        ev["reader_tokens_in"] = client.usage.last["prompt_tokens"]
                        ev["reader_tokens_out"] = client.usage.last["completion_tokens"]
                    if q["question_type"] == "event_ordering":
                        score, events, indices = judge.event_ordering(answer, q["rubric"])
                        ev["cutoff_results"][f"top_{c}"] = {"score": score, "generated_answer": answer, "events": events, "aligned": indices,
                                                             "memories_evaluated": min(c, len(memories))}
                    else:
                        nuggets = [dict(zip(("score", "raw"), judge.nugget(q["question"], n, answer))) | {"nugget": n} for n in q["rubric"]]
                        score = sum(n["score"] for n in nuggets) / len(nuggets) if nuggets else 0.0
                        ev["cutoff_results"][f"top_{c}"] = {"score": score, "generated_answer": answer, "nugget_scores": nuggets,
                                                             "memories_evaluated": min(c, len(memories))}
                ev["total_memories_retrieved"] = len(hits)
                top = ev["cutoff_results"][f"top_{cutoffs[-1]}"]["score"]
                print(f"  {qid:48s} {q['question_type']:24s} score {top:.2f}", flush=True)
            except Exception as exc:  # noqa: BLE001
                results["question_failures"] += 1
                ev["failed"] = model_ids.redact(exc)[:300]
                print(f"  {qid} FAILED: {model_ids.redact(exc)[:160]}", flush=True)
            results["evaluations"].append(ev)
        checkpoint()
    if not args.floor:
        try:
            results["server_config_after"] = client.config()
        except Exception as exc:  # noqa: BLE001 - the run is done; report, do not discard it
            results["server_config_after"] = {"error": model_ids.redact(exc)}
        bench.close_construction_record(results["construction"], results.get("server_config_after"))
    # after the server's counters are read, so the results file's cost block carries them (#79)
    checkpoint()
    instruments.warn_unfilled(results["cost"])
    out = os.path.join(args.output_dir, f"results_{COMPETENCY}_{args.split}_{datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')}.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, default=str)
    m = results["metrics_by_cutoff"][f"top_{cutoffs[-1]}"]["overall"]
    print(f"\nBEAM {args.split} {arm}: accuracy {m['accuracy']:.2f} (pass = score >= 0.5), avg score {m['avg_score']:.4f}, n={m['total']}, "
          f"failures {results['question_failures']}; ingest {results['ingest']}")
    print(f"saved: {home_paths.display(out)}")
    return 0


def bench_store(client, unit, user_id):
    """Store one unit with its anchor as the event time (the client's store() takes a position; the
    anchor is a date, so the request is made directly)."""
    payload = {"text": unit["text"], "memoryType": "semantic", "authority": "IMPORT", "userId": user_id, "topics": ["beam"], "namespace": "beam"}
    if unit.get("when") is not None:
        payload["occurredAt"] = unit["when"].isoformat().replace("+00:00", "Z")
    r = server_auth.post(f"{client.base_url}/api/v1/memories", json=payload, timeout=1800)
    r.raise_for_status()
    return r.json().get("data", {}).get("id")


if __name__ == "__main__":
    sys.exit(main())
