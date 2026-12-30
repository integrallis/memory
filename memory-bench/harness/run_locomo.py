#!/usr/bin/env python3
"""LoCoMo-10, judged two ways: the benchmark's own F1 and the Mem0 paper's LLM judge.

What this measures. LoCoMo (Maharana et al., ACL 2024) is the second conversational benchmark the
field's leaders quote. Its own metric is Porter-stemmed token F1 with per-category rules; the "J"
numbers the leaders cite are LLM-judged accuracy under the Mem0 paper's judge prompt (arXiv
2504.19413 Appendix A) on categories 1-4. One set of answers, both scorers, every category reported
separately -- temporal (2) and adversarial (5) in particular, because the field's own ablations win
and lose on different ones.

Protocol, read at source (locomo_protocol.json, generated from the parsed code; the LoCoMo files are
CC BY-NC 4.0 and stay outside this repository, see locomo_upstream/PROVENANCE.md):

- Ingest: every dialog turn of a conversation, both speakers, as one memory in a fresh scope per
  conversation: `Speaker said, "text"` plus ` and shared <caption>` when the turn carries an image
  caption (LoCoMo's 'dialog' RAG database), `occurredAt` = the session's date_time, `sessionId` = the
  session key.
- Read: top-k hits in retrieval-rank order, one line each `date_time: text`, then LoCoMo's QA_PROMPT
  (short phrase, exact words from the context; QA_PROMPT_CAT_5 for adversarial questions). Category 2
  questions get LoCoMo's temporal suffix; category 5 questions get its (a)/(b) option form with the
  order drawn deterministically per question id (LoCoMo draws it unseeded) and the choice mapped back
  as get_cat_5_answer does. 32 completion tokens, temperature 0.
- Score, LoCoMo: locomo_scoring.py (cross-checked against the clone's functions in the smoke).
- Score, Mem0 judge: ACCURACY_PROMPT verbatim, pinned gpt-4o-mini-2024-07-18 (the source says the
  alias), temperature 0, JSON object, label CORRECT -> 1, categories 1-4 only, gold unprocessed.
- Floor (--floor): LoCoMo has no no-memory arm; ours is CONV_START_PROMPT naming the two speakers,
  no conversation, then QA_PROMPT -- the same reader, both scorers.

Model ids are dated snapshots (model_ids.py). The id the vendor names on every response is counted.

    python run_locomo.py --run-tag locomo-r1 --require facts=false --output-dir ./results
    python run_locomo.py --floor --run-tag locomo-floor --output-dir ./results
"""

import argparse
import collections
import hashlib
import json
import os
import random
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone

import requests
import home_paths
import server_auth

import locomo_scoring
import instruments
import external_memory
import model_ids
import run_memory_bench as bench

HERE = os.path.dirname(os.path.abspath(__file__))
PROTOCOL = json.load(open(os.path.join(HERE, "locomo_protocol.json"), encoding="utf-8"))
P = PROTOCOL["prompts"]
COMPETENCY = "LoCoMo-10"
CATEGORY_NAMES = {int(k): v for k, v in PROTOCOL["dataset"]["categories"].items()}
JUDGED_CATEGORIES = PROTOCOL["scoring"]["mem0_judge"]["categories"]


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def load_dataset(path, allow_download):
    want = PROTOCOL["dataset"]["sha256"]
    if not os.path.exists(path):
        if not allow_download:
            raise SystemExit(f"dataset not found at {path}; pass --download to fetch it from {PROTOCOL['dataset']['url']}")
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        print(f"downloading {PROTOCOL['dataset']['url']} -> {path}", flush=True)
        with requests.get(PROTOCOL["dataset"]["url"], stream=True, timeout=600) as r:
            r.raise_for_status()
            with open(path + ".part", "wb") as f:
                for chunk in r.iter_content(1 << 20):
                    f.write(chunk)
        os.replace(path + ".part", path)
    got = sha256_of(path)
    if got != want:
        raise SystemExit(f"dataset digest mismatch at {path}: {got} != {want}; this is not the benchmark's file")
    data = json.load(open(path, encoding="utf-8"))
    n = sum(len(c["qa"]) for c in data)
    if len(data) != PROTOCOL["dataset"]["conversations"] or n != PROTOCOL["dataset"]["questions"]:
        raise SystemExit(f"expected {PROTOCOL['dataset']['conversations']} conversations / {PROTOCOL['dataset']['questions']} questions, found {len(data)} / {n}")
    return data, got


def parse_date(text):
    try:
        return datetime.strptime(text, "%I:%M %p on %d %B, %Y").replace(tzinfo=timezone.utc)
    except (ValueError, TypeError):
        return None


def sessions_of(conversation):
    """(session key, date_time, turns) in chronological key order."""
    keys = sorted((k for k in conversation if k.startswith("session_") and not k.endswith("_date_time")),
                  key=lambda k: int(k.split("_")[1]))
    return [(k, conversation.get(k + "_date_time", ""), conversation[k]) for k in keys]


def turn_text(turn):
    text = turn["speaker"] + P["said_infix"] + turn["text"] + '"'
    if turn.get("blip_caption"):
        text += P["shared_infix"] + turn["blip_caption"]
    return text


class Judge:
    """The Mem0 paper's judge, called as llm_judge.py calls it, with visible retries."""

    def __init__(self, model):
        self.model = model_ids.ref(model, "--judge-model")
        self.client = model_ids.client(self.model, timeout=bench.OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.response_models = collections.Counter()
        self.retries = 0
        self.unparsed = 0
        self.usage = instruments.Usage()

    def judge(self, question, gold, generated):
        prompt = PROTOCOL["judge"]["ACCURACY_PROMPT"].format(question=question, gold_answer=gold, generated_answer=generated)
        spec = PROTOCOL["scoring"]["mem0_judge"]["completion"]
        for attempt in range(bench.OPENAI_ATTEMPTS):
            try:
                response = self.client.chat.completions.create(
                    model=self.model, messages=[{"role": "user", "content": prompt}],
                    response_format=spec["response_format"], temperature=spec["temperature"])
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                self.usage.add(response)
                text = (response.choices[0].message.content or "").strip()
                try:
                    label = json.loads(text).get("label")
                except (ValueError, AttributeError):
                    self.unparsed += 1
                    label = None
                return (1 if label == "CORRECT" else 0), text
            except Exception as exc:  # noqa: BLE001
                self.retries += 1
                if attempt == bench.OPENAI_ATTEMPTS - 1:
                    raise
                wait = 2 ** attempt
                print(f"    [judge] attempt {attempt + 1} failed ({model_ids.redact(exc)}); retrying in {wait}s", flush=True)
                time.sleep(wait)
        raise RuntimeError("unreachable")


def probe(client_openai, model, label):
    kwargs = {"model": model, "messages": [{"role": "user", "content": "Say OK."}]}
    if model_ids.is_reasoning(model):
        kwargs["max_completion_tokens"] = 16
    else:
        kwargs.update(temperature=0.0, max_tokens=1)
    response = client_openai.chat.completions.create(**kwargs)
    served = getattr(response, "model", None) or "(unreported)"
    if not model_ids.served_as_asked(model, served):
        raise SystemExit(f"FATAL: {label} {model} was served as {served!r}; refusing to measure under a different snapshot")
    print(f"[probe] {label} {model} served under that name", flush=True)
    return response


def store_turn(client, text, user_id, session_id, occurred_at):
    payload = {"text": text, "memoryType": "semantic", "authority": "IMPORT", "userId": user_id, "namespace": "locomo",
               "sessionId": session_id, "source": "locomo", "topics": ["locomo"]}
    if occurred_at is not None:
        payload["occurredAt"] = occurred_at.isoformat().replace("+00:00", "Z")
    response = server_auth.post(f"{client.base_url}/api/v1/memories", json=payload, timeout=1800)
    response.raise_for_status()
    return response.json().get("data", {}).get("id")


def ingest(client, conversation, user_id, workers):
    items = []
    undated = 0
    for key, date_text, turns in sessions_of(conversation):
        when = parse_date(date_text)
        if when is None:
            undated += 1
        for t, turn in enumerate(turns):
            text = turn_text(turn)
            occurred = None if when is None else when.replace(second=min(59, t))
            items.append((key, date_text, turn["dia_id"], text, occurred))
    id_map, text_map = {}, {}
    failures = 0
    started = time.time()

    def one(item):
        key, date_text, dia_id, text, occurred = item
        text_map.setdefault((key, text), (key, date_text, dia_id, text))
        return (key, date_text, dia_id, text), store_turn(client, text, user_id, key, occurred)

    with ThreadPoolExecutor(max_workers=workers) as pool:
        for future in as_completed([pool.submit(one, item) for item in items]):
            try:
                value, memory_id = future.result()
                if memory_id:
                    id_map[memory_id] = value
                else:
                    failures += 1
            except Exception as exc:  # noqa: BLE001
                failures += 1
                print(f"    [store] failed: {model_ids.redact(exc)[:120]}", flush=True)
    return id_map, text_map, len(items), failures, undated, time.time() - started


def context_of(hits, id_map, text_map, k):
    """LoCoMo's get_rag_context in dialog mode: rank order, `date_time: text` per line."""
    lines, dia_ids = [], []
    unmapped = by_text = 0
    for hit in hits[:k]:
        value = id_map.get(hit.get("id"))
        if value is None:
            value = text_map.get((hit.get("sessionId"), (hit.get("text") or "").strip()))
            if value is not None:
                by_text += 1
        if value is None:
            unmapped += 1
            continue
        key, date_text, dia_id, text = value
        lines.append(date_text + P["context_date_sep"] + text)
        dia_ids.append(dia_id)
    return P["context_line_sep"].join(lines), dia_ids, unmapped, by_text


def question_for(qa, qid):
    """The question as LoCoMo's get_gpt_answers poses it, with the category-5 answer key."""
    category = qa["category"]
    if category == 2:
        return qa["question"] + P["temporal_suffix"], None
    if category == 5:
        # 444 of the 446 adversarial questions in locomo10.json carry only `adversarial_answer`
        # (the plausible wrong option); LoCoMo's own get_gpt_answers reads `answer` and would raise
        # on this release. The option text is the adversarial answer, which is what the (a)/(b)
        # form is for: the model must prefer 'Not mentioned in the conversation' over it.
        gold = str(qa.get("adversarial_answer", qa.get("answer")))
        form = qa["question"] + P["adversarial_option_format"]
        if random.Random(qid).random() < 0.5:
            return form.format(P["not_mentioned"], gold), {"a": P["not_mentioned"], "b": gold}
        return form.format(gold, P["not_mentioned"]), {"b": P["not_mentioned"], "a": gold}
    return qa["question"], None


def metrics_by_cutoff(rows, cutoffs):
    """The LoCoMo metrics at every cutoff, over the rows read at it, with that cutoff's prediction,
    F1 and judge label standing in for the headline's."""
    out = {}
    for c in cutoffs:
        key = str(c)
        pseudo = [{**r, **{k: v for k, v in (r.get("by_cutoff") or {}).get(key, {}).items() if k in ("prediction", "locomo_f1", "judge_label")}}
                  for r in rows if (r.get("by_cutoff") or {}).get(key) is not None]
        out[key] = metrics(pseudo) | {"n_rows": len(pseudo)}
    return out


def metrics(rows):
    by_cat_f1 = collections.defaultdict(list)
    by_cat_judge = collections.defaultdict(list)
    for r in rows:
        if r.get("failed"):
            continue
        by_cat_f1[r["category"]].append(r["locomo_f1"])
        if r.get("judge_label") is not None:
            by_cat_judge[r["category"]].append(r["judge_label"])
    f1_per = {CATEGORY_NAMES[c]: sum(v) / len(v) for c, v in sorted(by_cat_f1.items())}
    f1_all = [x for v in by_cat_f1.values() for x in v]
    j_per = {CATEGORY_NAMES[c]: sum(v) / len(v) for c, v in sorted(by_cat_judge.items())}
    j_all = [x for c, v in by_cat_judge.items() for x in v if c in JUDGED_CATEGORIES]
    counts = {CATEGORY_NAMES[c]: len(v) for c, v in sorted(by_cat_f1.items())}
    per_type = dict(j_per)
    if CATEGORY_NAMES[5] in f1_per:
        per_type["adversarial (LoCoMo rule)"] = f1_per[CATEGORY_NAMES[5]]
    return {
        "metric": "judged accuracy (Mem0-paper judge, categories 1-4) and LoCoMo F1 (all categories)",
        "overall": sum(j_all) / len(j_all) if j_all else None,
        "task_averaged": sum(j_per.values()) / len(j_per) if j_per else None,
        "per_type": per_type, "per_type_n": counts, "n": len(j_all), "abstention": None, "abstention_n": 0,
        "locomo_f1": {"overall": sum(f1_all) / len(f1_all) if f1_all else None, "per_category": f1_per, "n": len(f1_all)},
        "judge_per_category": j_per,
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default=os.environ.get("MEMORY_SERVER_URL", "http://localhost:8080"))
    ap.add_argument("--dataset", default=os.environ.get("LOCOMO_DATASET", "/root/datasets/locomo10.json"))
    ap.add_argument("--download", action="store_true")
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot>; unset, the local "
                         "$MEMORY_BENCH_LOCAL_MODEL or a refusal (#255)")
    ap.add_argument("--judge-model", default=None, type=model_ids.option("--judge-model"),
                    help="the judge, named as --model is. The Mem0-paper judge's source names the alias gpt-4o-mini, "
                         f"pinned here to its only snapshot, openai:{PROTOCOL['scoring']['mem0_judge']['model_pinned_here']}; "
                         "any other judge is recorded as a protocol deviation")
    ap.add_argument("--retrieve-num", type=int, default=50, help="top-k dialogs read, in rank order (LoCoMo's scripts use 5/10/25/50)")
    ap.add_argument("--store-workers", type=int, default=4)
    ap.add_argument("--floor", action="store_true")
    ap.add_argument("--conversations", default="", help="comma-separated sample ids to keep (default all 10)")
    ap.add_argument("--cutoffs", default="", metavar="K,K,...",
                    help="also read and judge the same retrieval at these k (the arm's --retrieve-num is always included); "
                         "one retrieval, one ingestion, a reader+judge pass per k (#76)")
    ap.add_argument("--judge-mode", choices=["answer", "sufficiency", "both", "f1"], default="answer",
                    help="answer: the Mem0 judge on the reader's answer (default); sufficiency: no reader, a judge asks whether "
                         "the retrieved context alone contains what the gold answer needs; both: both, with their agreement (#76); "
                         "f1: native LoCoMo F1 only, with no judge client or judge calls")
    ap.add_argument("--max-questions", type=int, default=None, help="per conversation")
    ap.add_argument("--run-tag", default=None)
    ap.add_argument("--retrieval-from", default=None, metavar="JSONL",
                    help="read an external system's retrieval (a retrieval log, `mem0_calibration.py convert`) instead of "
                         "this server: its ranked items under this arm's reader, prompt, judge and F1 (#81)")
    ap.add_argument("--retrieval-unit", choices=["memory"], default="memory",
                    help="what an item in --retrieval-from is; 'memory' = an extracted memory carrying its own text, "
                         "read in rank order as `date: text` lines (E113's dialog-mode reading)")
    ap.add_argument("--require", action="append", metavar="KEY=VALUE")
    ap.add_argument("--output-dir", default="./results")
    ap.add_argument("--checkpoint-every", type=int, default=50)
    args = ap.parse_args()
    if args.judge_mode == "f1":
        if args.judge_model is not None:
            raise SystemExit("--judge-model is unused with --judge-mode f1; omit it")
        model_ids.resolve_args(args, model="--model")
        judge_protocol = {"enabled": False, "reason": "native LoCoMo F1 only"}
    else:
        model_ids.resolve_args(args, model="--model", judge_model="--judge-model")
        judge_protocol = model_ids.protocol_pin(args.judge_model, PROTOCOL["scoring"]["mem0_judge"]["model_pinned_here"],
                                                "the judge")

    run_tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    arm = "floor" if args.floor else ("external-retrieval" if args.retrieval_from else
                                      ("native-f1" if args.judge_mode == "f1" else "judged"))
    external = external_sha = None
    if args.retrieval_from:
        external, external_sha, _ = external_memory.load_ranked(args.retrieval_from, args.retrieval_unit)
    max_tokens = PROTOCOL["reading"]["completion"]["max_tokens"]
    print(f"{COMPETENCY} {arm} arm — reader {args.model}, judge {args.judge_model}, k={args.retrieve_num}, tag {run_tag}")
    data, dataset_sha = load_dataset(args.dataset, args.download)
    conv_index = {c["sample_id"]: i for i, c in enumerate(data)}  # before filtering: mem0 names conversations by position
    if args.conversations:
        wanted = {s.strip() for s in args.conversations.split(",") if s.strip()}
        data = [c for c in data if c["sample_id"] in wanted]
    total_q = sum(min(len(c["qa"]), args.max_questions or len(c["qa"])) for c in data)
    print(f"conversations: {len(data)}, questions: {total_q}", flush=True)

    cutoffs = instruments.cutoff_plan(args.retrieve_num, args.cutoffs)
    client = bench.MemoryServerClient(args.base_url, COMPETENCY, args.model, max(cutoffs), "base", max_answer_tokens=max_tokens)
    judge = Judge(args.judge_model) if args.judge_mode != "f1" else None
    sufficiency = instruments.SufficiencyJudge(args.judge_model) if args.judge_mode in ("sufficiency", "both") else None
    instruments.record_probe(client, probe(client.openai, args.model, "reader"))
    if judge is not None:
        instruments.record_probe(judge, probe(judge.client, args.judge_model, "judge"))

    server_config = {}
    if not args.floor and external is None:
        if not client.healthy():
            raise SystemExit(f"server at {args.base_url} failed the health check")
        server_config = client.config()
        print("[config] " + "  ".join(f"{k}={v}" for k, v in server_config.items() if v != "" and not k.startswith("type.")))
        for requirement in args.require or []:
            key, _, expected = requirement.partition("=")
            actual = server_config.get(key)
            if actual is None:
                raise SystemExit(f"FATAL: server reports no setting named {key!r}; cannot verify arm")
            if actual != expected:
                raise SystemExit(f"FATAL: arm requires {key}={expected!r} but the server reports {actual!r}. Refusing to run.")
        if args.require:
            print(f"[config] verified: {', '.join(args.require)}", flush=True)

    results = {
        "competency": COMPETENCY, "arm": arm, "timestamp": datetime.now(timezone.utc).isoformat(),
        "config": home_paths.scrub_values(vars(args)), "run_tag": run_tag, "server_config": server_config,
        "construction": bench.construction_record(server_config, {"unit": PROTOCOL["ingest"]["unit"]}),
        "protocol": {"source": PROTOCOL["source"], "topk": args.retrieve_num, "cutoffs": cutoffs, "judge_mode": args.judge_mode, "reader_completion": PROTOCOL["reading"]["completion"],
                     "judge": PROTOCOL["scoring"]["mem0_judge"] if judge is not None else None,
                     "locomo_f1": PROTOCOL["scoring"]["locomo_f1"]},
        "dataset": {"path": args.dataset, "sha256": dataset_sha, "file": PROTOCOL["dataset"]["file"]},
        "external_retrieval": ({"path": args.retrieval_from, "sha256": external_sha, "unit": args.retrieval_unit,
                                "questions": len(external)} if external is not None else None),
        "reader_model": args.model, "reader_models_resolved": {},
        "judge_model": args.judge_model, "judge_models_resolved": {},
        "models": model_ids.provenance(), "judge_protocol": judge_protocol,
        "openai_retries": 0, "judge_retries": 0, "judge_unparsed": 0, "question_failures": 0,
        "rows": [], "judged": None, "ingest": {},
    }
    os.makedirs(args.output_dir, exist_ok=True)
    partial = os.path.join(args.output_dir, f"partial_{COMPETENCY}_{run_tag}.json")
    pred_path = os.path.join(args.output_dir, f"predictions_{run_tag}.jsonl")
    pred_f = open(pred_path, "w", encoding="utf-8")
    ingest_meter = instruments.IngestMeter("turn")
    results["ingest"] = ingest_meter.as_dict()
    excused = instruments.runner_excused(args.floor or external is not None, args.judge_mode == "sufficiency")

    def checkpoint():
        results["reader_models_resolved"] = dict(client.response_models)
        results["judge_models_resolved"] = dict(judge.response_models) if judge is not None else {}
        results["openai_retries"] = client.openai_retries
        results["judge_retries"] = judge.retries if judge is not None else 0
        results["judge_unparsed"] = judge.unparsed if judge is not None else 0
        results["judged"] = metrics(results["rows"])
        # The rows carry no store failures here (ingestion is per conversation), so the rejections
        # come from the meter, where the stores happen (#79).
        results["cost"] = instruments.judged_cost(results, client, judge, sufficiency, ingest_meter, excused=excused)
        results["judged_by_cutoff"] = metrics_by_cutoff(results["rows"], cutoffs) if len(cutoffs) > 1 else None
        results["sufficiency"] = (instruments.sufficiency_metrics(results["rows"], "category", "judge_label", exclude=lambda r: r.get("category") == 5)
                                  if sufficiency is not None else None)
        if sufficiency is not None:
            results["sufficiency_judge_models_resolved"] = dict(sufficiency.response_models)
            results["sufficiency_retries"] = sufficiency.retries
        with open(partial, "w", encoding="utf-8") as f:
            json.dump(results, f, indent=2, default=str)

    done = 0
    for conversation in data:
        sid = conversation["sample_id"]
        conv = conversation["conversation"]
        speakers = (conv.get("speaker_a", ""), conv.get("speaker_b", ""))
        id_map = text_map = None
        if not args.floor and external is None:
            user_id = f"{run_tag}-{sid}"
            id_map, text_map, stored, failures, undated, seconds = ingest(client, conv, user_id, args.store_workers)
            ingest_meter.add(stored, seconds, failures)
            results["ingest"] = ingest_meter.as_dict()
            print(f"[{sid}] stored {stored - failures}/{stored} turns in {seconds:.0f}s ({stored / seconds:.1f}/s), {failures} failed, {undated} undated sessions", flush=True)
        qas = conversation["qa"][: args.max_questions] if args.max_questions else conversation["qa"]
        for i, qa in enumerate(qas):
            qid = f"{sid}:{i}"
            category = qa["category"]
            row = {"question_id": qid, "sample_id": sid, "category": category, "category_name": CATEGORY_NAMES.get(category, "?"),
                   "question": qa["question"], "answer": qa.get("answer"), "adversarial_answer": qa.get("adversarial_answer"),
                   "evidence": qa.get("evidence", [])}
            try:
                posed, answer_key = question_for(qa, qid)
                template = P["QA_PROMPT_CAT_5"] if category == 5 else P["QA_PROMPT"]
                if args.floor:
                    prompt = P["CONV_START_PROMPT"].format(*speakers) + "\n\n" + template.format(posed)
                    row.update(retrieved=0, context_lines=0, unmapped=0, mapped_by_text=0)
                elif external is not None:
                    key = external_memory.locomo_key(conv_index[sid], i)
                    items = external.get(key)
                    if items is None:
                        raise KeyError(f"no retrieval results for {key} ({qid}) in {args.retrieval_from}")
                    sep, join = P["context_date_sep"], P["context_line_sep"]
                    context, lines = external_memory.memory_context(items, args.retrieve_num, sep, join)
                    contexts = {c: external_memory.memory_context(items, c, sep, join)[0] for c in cutoffs if c != args.retrieve_num}
                    prompt = context + "\n\n" + template.format(posed)
                    row.update(retrieved=len(items), context_lines=lines, unmapped=0, mapped_by_text=0,
                               external_key=key, evidence_recall=None)
                else:
                    hits = client.search(qa["question"], user_id, "locomo")
                    row["search_ms"] = client.last_search_ms
                    context, dia_ids, unmapped, by_text = context_of(hits, id_map, text_map, args.retrieve_num)
                    contexts = {c: context_of(hits, id_map, text_map, c)[0] for c in cutoffs if c != args.retrieve_num}
                    prompt = context + "\n\n" + template.format(posed)
                    evidence = [e.replace("(", "").replace(")", "") for e in qa.get("evidence", [])]
                    recall = (sum(1 for e in evidence if e in dia_ids) / len(evidence)) if evidence else None
                    row.update(retrieved=len(hits), context_lines=len(dia_ids), unmapped=unmapped, mapped_by_text=by_text,
                               context_dia_ids=dia_ids, evidence_recall=recall)
                def read_and_score(prompt_text):
                    if args.judge_mode == "sufficiency":
                        return None, None, None, None, None
                    raw_ = (client._complete([{"role": "user", "content": prompt_text}]) or "").strip()
                    pred_ = locomo_scoring.cat5_answer(raw_, answer_key) if answer_key else raw_
                    f1_ = locomo_scoring.score(category, pred_, qa.get("answer"))
                    if category in JUDGED_CATEGORIES and judge is not None:
                        label_, text_ = judge.judge(qa["question"], str(qa.get("answer")), pred_)
                    else:
                        label_, text_ = None, None
                    return raw_, pred_, f1_, label_, text_

                raw, prediction, f1, label, judge_text = read_and_score(prompt)
                row.update(posed_question=posed, raw_prediction=raw, prediction=prediction, locomo_f1=f1,
                           judge_label=label, judge_response=judge_text)
                if raw is not None:
                    row.update(reader_tokens_in=client.usage.last["prompt_tokens"], reader_tokens_out=client.usage.last["completion_tokens"])
                if sufficiency is not None and not args.floor:
                    if category == 5:
                        row.update(sufficient=None, sufficiency_response="(adversarial category: not judged)")
                    else:
                        sufficient, suff_text = sufficiency.judge(qa["question"], str(qa.get("answer")), context)
                        row.update(sufficient=sufficient, sufficiency_response=suff_text)
                if not args.floor and len(cutoffs) > 1:
                    by_cutoff = {str(args.retrieve_num): {"prediction": prediction, "locomo_f1": f1, "judge_label": label,
                                                         "sufficient": row.get("sufficient")}}
                    for c, context_c in contexts.items():
                        raw_c, pred_c, f1_c, label_c, _ = read_and_score(context_c + "\n\n" + template.format(posed))
                        entry_c = {"prediction": pred_c, "locomo_f1": f1_c, "judge_label": label_c}
                        if sufficiency is not None and category != 5:
                            entry_c["sufficient"] = sufficiency.judge(qa["question"], str(qa.get("answer")), context_c)[0]
                        by_cutoff[str(c)] = entry_c
                    row["by_cutoff"] = by_cutoff
                if prediction is not None:
                    print(json.dumps({"question_id": qid, "category": category, "prediction": prediction}), file=pred_f, flush=True)
                mark = "" if row["judge_label"] is None else (" J=yes" if row["judge_label"] else " J=NO ")
                if row.get("sufficient") is not None:
                    mark += " S=yes" if row["sufficient"] else " S=NO "
                f1_text = f"f1={row['locomo_f1']:.2f}" if row.get("locomo_f1") is not None else "no reader"
                print(f"[{done + 1}/{total_q}] {qid} cat{category} {CATEGORY_NAMES.get(category, '?'):11s} {f1_text}{mark}", flush=True)
            except Exception as exc:  # noqa: BLE001
                results["question_failures"] += 1
                row.update(failed=model_ids.redact(exc)[:300])
                print(f"[{done + 1}/{total_q}] {qid} FAILED: {model_ids.redact(exc)[:160]}", flush=True)
            results["rows"].append(row)
            done += 1
            if done % args.checkpoint_every == 0:
                checkpoint()

    pred_f.close()
    if not args.floor and external is None:
        try:
            results["server_config_after"] = client.config()
        except Exception as exc:  # noqa: BLE001
            results["server_config_after"] = {"error": model_ids.redact(exc)}
        bench.close_construction_record(results["construction"], results.get("server_config_after"))
    # After the server's counters are read, so the results file's cost block carries them and the
    # full ingestion (#79: it used to run before both, leaving those columns null).
    checkpoint()
    out = os.path.join(args.output_dir, f"results_{COMPETENCY}_{datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')}.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, default=str)
    try:
        os.remove(partial)
    except OSError:
        pass

    j = results["judged"]
    judged_text = f"{100 * j['overall']:.2f}" if j['overall'] is not None else "n/a"
    print(f"\n{COMPETENCY} {arm}: Mem0-judge accuracy (cats 1-4) {judged_text}  "
          f"LoCoMo F1 (all) {100 * (j['locomo_f1']['overall'] or 0):.2f}  (n={j['n']} judged, {j['locomo_f1']['n']} scored)")
    for name, acc in j["judge_per_category"].items():
        print(f"  judge {name:12s} {100 * acc:6.2f}   F1 {100 * j['locomo_f1']['per_category'][name]:6.2f}  (n={j['per_type_n'][name]})")
    if CATEGORY_NAMES[5] in j["locomo_f1"]["per_category"]:
        print(f"  adversarial (LoCoMo rule) {100 * j['locomo_f1']['per_category'][CATEGORY_NAMES[5]]:6.2f}  (n={j['per_type_n'][CATEGORY_NAMES[5]]})")
    if results["question_failures"]:
        print(f"\n*** {results['question_failures']} QUESTION(S) FAILED — this arm is not comparable to one that saw none. ***")
    instruments.warn_unfilled(results["cost"])
    if judge is not None and judge.unparsed:
        print(f"\n*** {judge.unparsed} judge response(s) were not parseable JSON and counted as WRONG. ***")
    for label, counter, pinned in (("READER", client.response_models, args.model),
                                    ("JUDGE", judge.response_models if judge is not None else {}, args.judge_model)):
        if counter and set(counter) != {pinned}:
            print(f"\n*** {label} DRIFT: asked for {pinned}, responses named {dict(counter)}. ***")
    print(f"saved: {home_paths.display(out)}\npredictions: {home_paths.display(pred_path)}")


if __name__ == "__main__":
    main()
