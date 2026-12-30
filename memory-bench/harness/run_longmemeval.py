#!/usr/bin/env python3
"""LongMemEval-S, judged: the benchmark's own reading prompt, its own judge, its own metric.

What this measures and what it does not. The field's leader band on LongMemEval is LLM-judged
accuracy (self-reported 94-96, `sota-review-competitive-gaps-2026-10-30.md`). Until now we had only
retrieval recall on this set (E5), which is a different quantity and must never be set beside those
numbers. This arm produces the comparable one: for every question, the history is ingested through
the running server, the question is asked, the top-k hits are read with the benchmark's reading
prompt by the pinned reader, and the answer is judged by the benchmark's judge model under its own
per-type prompt. The number it reports is "judged accuracy" and is labelled so.

Protocol, read at source (longmemeval_upstream/, commit 9e0b455f; `lme_protocol.json` is generated
from those files, never retyped):

- Index: at turn granularity the benchmark indexes USER turns only, by content
  (run_retrieval.py `process_item_flat_index`). So does this arm, as one memory per user turn in a
  fresh scope per question, carrying the session's date as `occurredAt` and the session id as
  `sessionId`. `--index-roles both` stores assistant turns as well; that is an ablation, not the
  protocol.
- Read: a retrieved turn is expanded to its round (the turn and the one after it), rounds are
  sorted by session date and written as `### Session i` blocks in the benchmark's json history
  format, truncated to the model's window minus the generation budget minus 1000 tokens, and fed to
  the "con" reading prompt (step-by-step), 800 completion tokens, temperature 0
  (run_generation.py). Top-k defaults to the benchmark's 50.
- Judge: `gpt-4o-2024-08-06`, the per-type prompt, 10 tokens, temperature 0, label = "yes" in the
  response (evaluate_qa.py). Abstention questions (`_abs` ids) use the abstention prompt.
- Metrics: per-type accuracy, task-averaged accuracy (mean of the six types), overall accuracy,
  abstention accuracy (print_qa_metrics.py). The hypotheses are also written in the benchmark's
  jsonl format so its own `evaluate_qa.py` can judge them independently of this file.

The floor. `--floor` skips ingestion and retrieval and asks the reader the question alone, under the
benchmark's own no-retrieval prompt. Every judged number is reported beside this: a reader that
answers from parametric memory scores above zero with no memory at all (E54 is the same lesson on
MemoryAgentBench), and a system's contribution is the margin over that floor, not the raw number.

Model ids are dated snapshots (model_ids.py); an alias is refused. The id the vendor names on every
response is counted into the result (`reader_models_resolved`, `judge_models_resolved`).

    python run_longmemeval.py --run-tag lme-r1 --require facts=false --output-dir ./results
    python run_longmemeval.py --floor --run-tag lme-floor --output-dir ./results
"""

import argparse
import collections
import hashlib
import json
import os
import sys
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone

import requests
import home_paths
import server_auth
import tiktoken

import model_ids
import run_memory_bench as bench
import instruments
import external_memory
from instruments import SUFFICIENCY_PROMPT, SufficiencyJudge, cutoff_plan  # noqa: F401 - re-exported for check_cutoffs

HERE = os.path.dirname(os.path.abspath(__file__))
PROTOCOL = json.load(open(os.path.join(HERE, "lme_protocol.json"), encoding="utf-8"))
COMPETENCY = "LongMemEval-S"


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def load_dataset(path, allow_download, spec=None):
    """The benchmark's released file, digest-checked. Downloaded from its published URL when
    absent and allowed: an unfetched public file is "not done yet", not a blocker. `spec` is the
    protocol's dataset entry (the S split by default; the oracle split for the #78 control)."""
    spec = spec or PROTOCOL["dataset"]
    want = spec["sha256"]
    if not os.path.exists(path):
        if not allow_download:
            raise SystemExit(f"dataset not found at {path}; pass --download to fetch it from {spec['url']}")
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        print(f"downloading {spec['url']} -> {path}", flush=True)
        with requests.get(spec["url"], stream=True, timeout=600) as r:
            r.raise_for_status()
            with open(path + ".part", "wb") as f:
                for chunk in r.iter_content(1 << 20):
                    f.write(chunk)
        os.replace(path + ".part", path)
    got = sha256_of(path)
    if got != want:
        raise SystemExit(f"dataset digest mismatch at {path}: {got} != {want}; this is not the benchmark's file")
    data = json.load(open(path, encoding="utf-8"))
    if len(data) != spec["questions"]:
        raise SystemExit(f"expected {spec['questions']} questions, found {len(data)}")
    return data, got


def parse_date(text):
    """'2023/05/20 (Sat) 02:21' as the benchmark writes it; None when it does not parse."""
    try:
        return datetime.strptime(text, "%Y/%m/%d (%a) %H:%M").replace(tzinfo=timezone.utc)
    except (ValueError, TypeError):
        return None


class Judge:
    """The benchmark's judge, called the way evaluate_qa.py calls it, with visible retries."""

    def __init__(self, model):
        self.model = model_ids.ref(model, "--judge-model")
        self.client = model_ids.client(self.model, timeout=bench.OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.response_models = collections.Counter()
        self.retries = 0
        self.usage = instruments.Usage()
        self.spec = PROTOCOL["judge"]

    def prompt(self, question_type, question_id, question, answer, hypothesis):
        if self.spec["abstention_rule"] == "'_abs' in question_id" and "_abs" in question_id:
            template = self.spec["templates"]["abstention"]
        else:
            template = self.spec["templates"][question_type]
        return template.format(question, answer, hypothesis)

    def judge(self, question_type, question_id, question, answer, hypothesis):
        prompt = self.prompt(question_type, question_id, question, answer, hypothesis)
        for attempt in range(bench.OPENAI_ATTEMPTS):
            try:
                response = self.client.chat.completions.create(
                    model=self.model, messages=[{"role": "user", "content": prompt}],
                    n=self.spec["completion"]["n"], temperature=self.spec["completion"]["temperature"],
                    max_tokens=self.spec["completion"]["max_tokens"])
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                self.usage.add(response)
                text = (response.choices[0].message.content or "").strip()
                return "yes" in text.lower(), text
            except Exception as exc:  # noqa: BLE001 - transport faults are the point
                self.retries += 1
                if attempt == bench.OPENAI_ATTEMPTS - 1:
                    raise
                wait = 2 ** attempt
                print(f"    [judge] attempt {attempt + 1} failed ({model_ids.redact(exc)}); retrying in {wait}s", flush=True)
                time.sleep(wait)
        raise RuntimeError("unreachable")


def hit_keys(hits, id_map, text_map):
    """Each hit as the (session, turn) it mapped to, or None, so a result can be re-read at another
    cutoff without the server: what `history_string` resolves, kept beside the row."""
    keys = []
    for hit in hits:
        key = id_map.get(hit.get("id"))
        if key is None:
            key = text_map.get((hit.get("sessionId"), (hit.get("text") or "").strip()))
        keys.append([key[0], key[1]] if key is not None else None)
    return keys


def metrics_by_cutoff(rows, cutoffs):
    """The judged metrics at every cutoff, each computed over the rows that were read at it."""
    out = {}
    for c in cutoffs:
        key = str(c)
        pseudo = []
        for r in rows:
            at = (r.get("by_cutoff") or {}).get(key)
            if at is None or at.get("label") is None:
                continue
            pseudo.append({**r, "label": at["label"]})
        out[key] = metrics(pseudo) | {"n_rows": len(pseudo)}
    return out


def sufficiency_metrics(rows):
    """LongMemEval's view of the shared instrument: by question type, the answer judge's label, and
    abstention questions left out."""
    return instruments.sufficiency_metrics(rows, "question_type", "label", exclude=lambda r: bool(r.get("abstention")))


def probe(client_openai, model, label):
    """One token, once: the vendor serves the pinned id under that name, or the run stops here."""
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
    payload = {
        "text": text, "memoryType": "semantic", "authority": "IMPORT", "userId": user_id, "namespace": "longmemeval",
        "sessionId": session_id, "source": "longmemeval", "topics": ["longmemeval"],
    }
    if occurred_at is not None:
        payload["occurredAt"] = occurred_at.isoformat().replace("+00:00", "Z")
    response = server_auth.post(f"{client.base_url}/api/v1/memories", json=payload, timeout=1800)
    response.raise_for_status()
    return response.json().get("data", {}).get("id")


def session_text(session, roles):
    """One session as one memory: the user turns joined by newlines (what MemPalace raw indexes),
    or both roles as 'role: content' lines."""
    lines = []
    for turn in session:
        content = (turn.get("content") or "").strip()
        if not content or (roles == "user" and turn.get("role") != "user"):
            continue
        lines.append(content if roles == "user" else f"{turn.get('role')}: {content}")
    return "\n".join(lines)


def ingest(client, entry, user_id, roles, workers, unit="turn"):
    """Every indexed turn of the question's history into one fresh scope -- or, with unit
    'session', one memory per session (#67: the unit W1.4 measured as the leader's advantage).
    Returns the id map and counts; a failed store is counted, never hidden."""
    items = []
    undated = 0
    for s, (session_id, date_text, session) in enumerate(
            zip(entry["haystack_session_ids"], entry["haystack_dates"], entry["haystack_sessions"])):
        when = parse_date(date_text)
        if when is None:
            undated += 1
        if unit == "session":
            text = session_text(session, roles)
            if text:
                items.append((s, None, text, session_id, when))
            continue
        for t, turn in enumerate(session):
            if roles == "user" and turn.get("role") != "user":
                continue
            content = (turn.get("content") or "").strip()
            if not content:
                continue
            occurred = None if when is None else when.replace(second=min(59, t))
            items.append((s, t, content, session_id, occurred))
    id_map = {}
    # The second key, by (session id, text). Measured 2026-11-01: the server's near-duplicate
    # admission writes the candidate under its own id but answers with the NEIGHBOUR's id (273
    # stores, 253 distinct ids returned, 39 sharing one), so 2-4 of 50 hits per question carried
    # ids no store response had named. The text and session id are what the harness itself sent,
    # so they identify the turn exactly. Filed as a server defect; this keeps the arm honest
    # meanwhile and counts how often it was needed.
    text_map = {}
    failures = 0
    started = time.time()

    def one(item):
        s, t, content, session_id, occurred = item
        text_map.setdefault((session_id, content), (s, t))
        return (s, t), store_turn(client, content, user_id, session_id, occurred)

    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [pool.submit(one, item) for item in items]
        for future in as_completed(futures):
            try:
                key, memory_id = future.result()
                if memory_id:
                    id_map[memory_id] = key
                else:
                    failures += 1
            except Exception as exc:  # noqa: BLE001 - one lost turn must not lose the question
                failures += 1
                print(f"    [store] failed: {model_ids.redact(exc)[:120]}", flush=True)
    return id_map, text_map, len(items), failures, undated, time.time() - started


def history_string(entry, hits, id_map, text_map, k, history_format):
    """The benchmark's flat-turn reading context: each hit expanded to its round, rounds sorted by
    session date, written as Session blocks (run_generation.py prepare_prompt)."""
    rounds = []
    unmapped = 0
    by_text = 0
    unmapped_hits = []
    for hit in hits[:k]:
        key = id_map.get(hit.get("id"))
        if key is None:
            key = text_map.get((hit.get("sessionId"), (hit.get("text") or "").strip()))
            if key is not None:
                by_text += 1
        if key is None:
            # A hit that is not one of the turns this question stored. Recorded rather than
            # dropped silently: the smoke of 2026-11-01 saw 3-4 of 50 per question and the cause
            # has to be read off these, not guessed.
            unmapped += 1
            unmapped_hits.append({k_: hit.get(k_) for k_ in ("id", "memoryType", "sessionId", "userId", "namespace")}
                                 | {"text": (hit.get("text") or "")[:160]})
            continue
        s, t = key
        session = entry["haystack_sessions"][s]
        if t is None:
            # a session unit: the whole session is read (run_generation.py's flat-session branch)
            chunk = [dict(turn) for turn in session]
        else:
            chunk = [dict(session[t])]
            if t + 1 < len(session):
                chunk.append(dict(session[t + 1]))
        for turn in chunk:
            turn.pop("has_answer", None)
        rounds.append((entry["haystack_dates"][s], chunk))
    rounds.sort(key=lambda x: x[0])
    block = PROTOCOL["reading"]["session_block"]
    text = ""
    for i, (date, chunk) in enumerate(rounds):
        if history_format == "json":
            sess = PROTOCOL["reading"]["json_session_prefix"] + json.dumps(chunk)
        else:
            sess = "".join(PROTOCOL["reading"]["nl_turn_format"].format(turn["role"], turn["content"].strip())
                           for turn in chunk)
        text += block.format(i + 1, date, sess)
    return text, len(rounds), unmapped, unmapped_hits, by_text


def load_external_retrieval(path):
    """A LongMemEval-format retrieval log: question_id -> ranked corpus ids. The file's own sha256 is
    recorded in the results so the retrieval it stands for can be named exactly."""
    ranked = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            if not line.strip():
                continue
            row = json.loads(line)
            ranked[row["question_id"]] = [it["corpus_id"] for it in row["retrieval_results"]["ranked_items"]]
    return ranked, sha256_of(path)


def history_from_external(entry, corpus_ids, unit, k, history_format):
    """run_generation.py's flat-session / flat-turn branches over an external ranking: sessions by id
    (the 'noans_'/'answer_' spelling normalised as upstream does), or turns expanded to rounds."""
    index = {sid: i for i, sid in enumerate(entry["haystack_session_ids"])}
    rounds = []
    unmapped = 0
    for cid in corpus_ids[:k]:
        sid = cid.replace("noans_", "answer_")
        if unit == "turn" and "_turn_" in sid:
            sid, t = sid.rsplit("_turn_", 1)
            s = index.get(sid)
            if s is None:
                unmapped += 1
                continue
            session = entry["haystack_sessions"][s]
            # MemPalace numbers user turns from 0 within the session; map to the turn position
            user_positions = [p for p, turn in enumerate(session) if turn.get("role") == "user"]
            try:
                pos = user_positions[int(t)]
            except (ValueError, IndexError):
                unmapped += 1
                continue
            chunk = [dict(session[pos])]
            if pos + 1 < len(session):
                chunk.append(dict(session[pos + 1]))
        else:
            s = index.get(sid)
            if s is None:
                unmapped += 1
                continue
            chunk = [dict(turn) for turn in entry["haystack_sessions"][s]]
        for turn in chunk:
            turn.pop("has_answer", None)
        rounds.append((entry["haystack_dates"][s], chunk))
    rounds.sort(key=lambda x: x[0])
    block = PROTOCOL["reading"]["session_block"]
    text = ""
    for i, (date, chunk) in enumerate(rounds):
        if history_format == "json":
            sess = PROTOCOL["reading"]["json_session_prefix"] + json.dumps(chunk)
        else:
            sess = "".join(PROTOCOL["reading"]["nl_turn_format"].format(turn["role"], turn["content"].strip())
                           for turn in chunk)
        text += block.format(i + 1, date, sess)
    return text, len(rounds), unmapped


def truncate(text, encoding, limit):
    tokens = encoding.encode(text, allowed_special={"<|endoftext|>"})
    if len(tokens) <= limit:
        return text, len(tokens), False
    return encoding.decode(tokens[:limit]), limit, True


def metrics(rows):
    by_type = collections.defaultdict(list)
    abstention = []
    for r in rows:
        if r.get("label") is None:
            continue
        by_type[r["question_type"]].append(1 if r["label"] else 0)
        if r["abstention"]:
            abstention.append(1 if r["label"] else 0)
    per_type = {t: sum(v) / len(v) for t, v in sorted(by_type.items())}
    counts = {t: len(v) for t, v in sorted(by_type.items())}
    all_labels = [x for v in by_type.values() for x in v]
    return {
        "metric": "judged accuracy (LongMemEval evaluate_qa.py protocol)",
        "per_type": per_type, "per_type_n": counts,
        "task_averaged": sum(per_type.values()) / len(per_type) if per_type else None,
        "overall": sum(all_labels) / len(all_labels) if all_labels else None,
        "abstention": sum(abstention) / len(abstention) if abstention else None,
        "abstention_n": len(abstention), "n": len(all_labels),
    }


def write_prediction(hypotheses, judged, row, judge_model):
    """Both JSONL exports are projections of the checkpoint's completed rows."""
    if row.get("hypothesis") is None or row.get("failed"):
        return
    prediction = {"question_id": row["question_id"], "hypothesis": row["hypothesis"]}
    print(json.dumps(prediction), file=hypotheses, flush=True)
    print(json.dumps({**prediction, "autoeval_label": {"model": judge_model, "label": row["label"]}}),
          file=judged, flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-url", default=os.environ.get("MEMORY_SERVER_URL", "http://localhost:8080"))
    ap.add_argument("--dataset", default=os.environ.get("LME_DATASET", "/root/datasets/longmemeval_s_cleaned.json"))
    ap.add_argument("--download", action="store_true", help="fetch the dataset from its published URL if absent")
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the reader: local:<id>, or hosted by opt-in as openai:<dated snapshot>; unset, the "
                         "local $MEMORY_BENCH_LOCAL_MODEL or a refusal (#255). The benchmark's own reader pin is "
                         "openai:gpt-4o-mini-2024-07-18")
    ap.add_argument("--judge-model", default=None, type=model_ids.option("--judge-model"),
                    help="the judge, named as --model is. The benchmark fixes openai:"
                         f"{PROTOCOL['judge']['model']} and its metric printer asserts it; any other judge is "
                         "recorded as a protocol deviation")
    ap.add_argument("--retrieve-num", type=int, default=PROTOCOL["reading"]["defaults"]["topk_context"],
                    help="top-k turns read, each expanded to its round; the benchmark's default is 50")
    ap.add_argument("--store-workers", type=int, default=4)
    ap.add_argument("--index-unit", choices=["turn", "session"], default="turn",
                    help="what one memory is: a turn (the benchmark's turn index; every cell before #67) or a whole "
                         "session (the user turns joined, as the calibrated leader indexes; with --index-roles both, "
                         "both roles). A session hit is read whole, a turn hit as its round")
    ap.add_argument("--index-roles", choices=["user", "both"], default="user",
                    help="which turns become memories; the benchmark indexes user turns only")
    ap.add_argument("--reading", choices=["cot", "direct"], default="cot",
                    help="the benchmark's 'con' step-by-step prompt (recommended upstream) or the direct one")
    ap.add_argument("--history-format", choices=["json", "nl"], default="json")
    ap.add_argument("--floor", action="store_true", help="no memory: the reader alone under the no-retrieval prompt")
    ap.add_argument("--retrieval-from", default=None, metavar="JSONL",
                    help="read retrieval results from a LongMemEval-format retrieval log (one line per question with "
                         "retrieval_results.ranked_items[].corpus_id) instead of this server: an external system's "
                         "retrieval under this arm's reader, judge and floor (W1.4)")
    ap.add_argument("--retrieval-unit", choices=["session", "turn", "memory"], default="session",
                    help="what a corpus_id in --retrieval-from names; with 'session' the whole session is read "
                         "(run_generation.py flat-session), with 'turn' the turn is expanded to its round (flat-turn), "
                         "with 'memory' the item is an extracted memory carrying its own text (mem0, #81): the top k "
                         "by rank, read oldest-first, one block per date")
    ap.add_argument("--cutoffs", default="", metavar="K,K,...",
                    help="also read and judge the same retrieval at these k (the arm's --retrieve-num is always "
                         "included); one retrieval, one ingestion, a reader+judge pass per k (#76)")
    ap.add_argument("--judge-mode", choices=["answer", "sufficiency", "both"], default="answer",
                    help="answer: the benchmark's judge on the reader's answer (default); sufficiency: no reader, "
                         "a judge asks whether the retrieved context alone contains what the gold answer needs; "
                         "both: answer and sufficiency on the same retrieval, with their agreement reported (#76)")
    ap.add_argument("--split", choices=["s", "oracle"], default="s",
                    help="s: LongMemEval-S (the benchmark); oracle: the same questions with only their evidence "
                         "sessions as the haystack -- a control that is never a headline and is never averaged with "
                         "an S result (#78)")
    ap.add_argument("--max-questions", type=int, default=None)
    ap.add_argument("--types", default="", help="comma-separated question types to keep (default all)")
    ap.add_argument("--shard", default=None, metavar="i/n", help="question list strided into n shards; run shard i (1-based)")
    ap.add_argument("--run-tag", default=None)
    ap.add_argument("--require", action="append", metavar="KEY=VALUE",
                    help="assert the server reports this setting before running; repeatable")
    ap.add_argument("--output-dir", default="./results")
    ap.add_argument("--checkpoint-every", type=int, default=10)
    ap.add_argument("--resume", default=None, metavar="PARTIAL_JSON",
                    help="continue a run from its checkpoint: rows already judged (or failed) are kept, their questions "
                         "skipped, the jsonl outputs appended; the run tag must be the checkpoint's. A run stopped by a "
                         "time limit is resumed, never re-judged, so the record keeps one verdict per question")
    args = ap.parse_args()
    if args.resume:
        checkpoint = json.load(open(args.resume, encoding="utf-8"))
        if (checkpoint.get("cost") or {}).get("execution_version") != 3:
            raise SystemExit("--resume: legacy checkpoint lacks complete preflight execution accounting")
    model_ids.resolve_args(args, model="--model", judge_model="--judge-model")
    judge_protocol = model_ids.protocol_pin(args.judge_model, PROTOCOL["judge"]["model"], "the judge")

    run_tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d%H%M%S")
    dataset_spec = PROTOCOL["dataset"] if args.split == "s" else PROTOCOL["dataset_oracle"]
    if args.split == "oracle" and os.path.basename(args.dataset) == PROTOCOL["dataset"]["file"]:
        # the S default path with the oracle split asked for: point at the oracle file beside it
        args.dataset = os.path.join(os.path.dirname(args.dataset), dataset_spec["file"])
    arm = "floor" if args.floor else ("external-retrieval" if args.retrieval_from else "judged")
    if args.index_unit == "session" and not args.floor and not args.retrieval_from:
        arm += "-session"
    if args.split == "oracle":
        arm += "-oracle"
    if args.retrieval_from and args.retrieval_unit == "memory":
        external, external_sha, _ = external_memory.load_ranked(args.retrieval_from, "memory")
    else:
        external, external_sha = (load_external_retrieval(args.retrieval_from) if args.retrieval_from else (None, None))
    gen_length = PROTOCOL["reading"]["gen_length"][args.reading]
    model_max = PROTOCOL["reading"]["model_max_length"].get(args.model, 128000)
    context_limit = model_max - gen_length - 1000
    encoding = tiktoken.get_encoding("o200k_base")

    print(f"LongMemEval-S {arm} arm — reader {args.model}, judge {args.judge_model}, k={args.retrieve_num}, "
          f"reading={args.reading}, history={args.history_format}, index-roles={args.index_roles}, tag {run_tag}")
    data, dataset_sha = load_dataset(args.dataset, args.download, dataset_spec)
    questions = data
    if args.types:
        wanted = {t.strip() for t in args.types.split(",") if t.strip()}
        questions = [q for q in questions if q["question_type"] in wanted]
    if args.shard:
        i, _, n = args.shard.partition("/")
        i, n = int(i), int(n)
        questions = questions[i - 1::n]
    if args.max_questions:
        questions = questions[: args.max_questions]
    print(f"questions: {len(questions)} of {len(data)}", flush=True)

    cutoffs = cutoff_plan(args.retrieve_num, args.cutoffs)
    client = bench.MemoryServerClient(args.base_url, COMPETENCY, args.model, max(cutoffs), "base",
                                      max_answer_tokens=gen_length)
    judge = Judge(args.judge_model)
    sufficiency = SufficiencyJudge(args.judge_model) if args.judge_mode in ("sufficiency", "both") else None
    instruments.record_probe(client, probe(client.openai, args.model, "reader"))
    instruments.record_probe(judge, probe(judge.client, args.judge_model, "judge"))

    server_config = {}
    if not args.floor and not args.retrieval_from:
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
        "construction": bench.construction_record(server_config, {"index_unit": args.index_unit, "index_roles": args.index_roles}),
        "protocol": {"source": PROTOCOL["source"], "reading": args.reading, "history_format": args.history_format,
                     "topk": args.retrieve_num, "index_roles": args.index_roles, "index_unit": args.index_unit, "gen_length": gen_length,
                     "cutoffs": cutoffs, "judge_mode": args.judge_mode,
                     "context_limit_tokens": context_limit, "judge_completion": PROTOCOL["judge"]["completion"]},
        "dataset": {"path": args.dataset, "sha256": dataset_sha, "file": dataset_spec["file"], "split": args.split,
                    "control": bool(dataset_spec.get("control"))},
        "split": args.split,
        "external_retrieval": ({"path": args.retrieval_from, "sha256": external_sha, "unit": args.retrieval_unit,
                                "questions": len(external)} if external is not None else None),
        "reader_model": args.model, "reader_models_resolved": {},
        "judge_model": args.judge_model, "judge_models_resolved": {},
        "models": model_ids.provenance(), "judge_protocol": judge_protocol,
        "openai_retries": 0, "judge_retries": 0, "question_failures": 0,
        "rows": [], "judged": None, "ingest": {},
    }
    os.makedirs(args.output_dir, exist_ok=True)
    partial = os.path.join(args.output_dir, f"partial_{COMPETENCY}_{run_tag}.json")
    hyp_path = os.path.join(args.output_dir, f"hypotheses_{run_tag}.jsonl")
    judged_path = os.path.join(args.output_dir, f"judged_{run_tag}.jsonl")
    resumed = {}
    prior = {}
    prior_cost = None
    ingest_unit = args.index_unit  # "turn", or a whole session with --index-unit session
    ingest_meter = instruments.IngestMeter(ingest_unit)
    results["ingest"] = ingest_meter.as_dict()
    excused = instruments.runner_excused(args.floor or bool(args.retrieval_from), args.judge_mode == "sufficiency")
    if args.resume:
        prior = json.load(open(args.resume, encoding="utf-8"))
        if prior.get("run_tag") != run_tag:
            raise SystemExit(f"--resume: the checkpoint's run tag is {prior.get('run_tag')!r}; pass --run-tag {prior.get('run_tag')}")
        for r in prior.get("rows", []):
            if r.get("label") is not None or r.get("failed"):
                resumed[r["question_id"]] = r
        results["rows"] = list(resumed.values())
        results["question_failures"] = sum(1 for r in resumed.values() if r.get("failed"))
        # The checkpoint's own ingestion and hosted calls, so the resumed result accounts for the
        # work of both processes (#79). A checkpoint written before the meter existed has an empty
        # ingest record; its kept rows carry their own ingestion.
        prior_ingest = prior.get("ingest") or {}
        ingest_meter = (instruments.IngestMeter(ingest_unit, prior_ingest) if prior_ingest.get("seconds") is not None
                        else instruments.IngestMeter.from_rows(ingest_unit, resumed.values(), "turns_stored", "ingest_seconds", "store_failures"))
        results["ingest"] = ingest_meter.as_dict()
        prior_cost = prior.get("cost")
        results["resumed_from"] = {"checkpoint": os.path.basename(args.resume), "rows": len(resumed), "prior_reader_models_resolved": prior.get("reader_models_resolved"),
                                   "prior_judge_models_resolved": prior.get("judge_models_resolved"), "prior_openai_retries": prior.get("openai_retries"),
                                   "prior_judge_retries": prior.get("judge_retries")}
        print(f"[resume] {len(resumed)} questions kept from {home_paths.display(args.resume)}; {len(questions) - len(resumed)} to go", flush=True)
    # Rebuild from committed rows: an interrupted process may have appended extra questions,
    # a duplicate verdict or a torn line. The checkpoint also lets a copied run rebuild missing
    # exports. Never reuse an uncheckpointed answer for a question we are about to answer again.
    hyp_f = open(hyp_path, "w", encoding="utf-8")
    judged_f = open(judged_path, "w", encoding="utf-8")
    for row in resumed.values():
        write_prediction(hyp_f, judged_f, row, prior.get("judge_model", args.judge_model))

    def checkpoint():
        # The prior checkpoint is immutable during this process: adding it at every checkpoint
        # counts both halves without adding the preceding checkpoint a second time (#248).
        results["reader_models_resolved"] = dict(collections.Counter(prior.get("reader_models_resolved") or {}) + client.response_models)
        results["judge_models_resolved"] = dict(collections.Counter(prior.get("judge_models_resolved") or {}) + judge.response_models)
        results["openai_retries"] = (prior.get("openai_retries") or 0) + client.openai_retries
        results["judge_retries"] = (prior.get("judge_retries") or 0) + judge.retries
        results["judged"] = metrics(results["rows"])
        results["cost"] = instruments.judged_cost(results, client, judge, sufficiency, ingest_meter,
                                                  prior=prior_cost, excused=excused)
        results["judged_by_cutoff"] = metrics_by_cutoff(results["rows"], cutoffs) if len(cutoffs) > 1 else None
        results["sufficiency"] = sufficiency_metrics(results["rows"]) if sufficiency is not None else None
        if sufficiency is not None:
            results["sufficiency_judge_models_resolved"] = dict(collections.Counter(prior.get("sufficiency_judge_models_resolved") or {}) + sufficiency.response_models)
            results["sufficiency_retries"] = (prior.get("sufficiency_retries") or 0) + sufficiency.retries
        with open(partial, "w", encoding="utf-8") as f:
            json.dump(results, f, indent=2, default=str)

    for index, entry in enumerate(questions):
        qid = entry["question_id"]
        if qid in resumed:
            continue
        row = {"question_id": qid, "question_type": entry["question_type"], "abstention": "_abs" in qid,
               "question": entry["question"], "answer": entry["answer"], "question_date": entry["question_date"]}
        try:
            if args.floor:
                template = PROTOCOL["reading"]["templates"]["no_retrieval"]
                if args.reading == "cot":
                    template += PROTOCOL["reading"]["templates"]["no_retrieval_cot_suffix"]
                prompt = template.format(entry["question"])
                row.update(turns_stored=0, store_failures=0, retrieved=0, rounds=0, unmapped=0, ingest_seconds=0.0)
            elif external is not None:
                ids = external.get(qid)
                if ids is None:
                    raise KeyError(f"no retrieval results for {qid} in {args.retrieval_from}")
                if args.retrieval_unit == "memory":
                    block = PROTOCOL["reading"]["session_block"]
                    history, rounds = external_memory.memory_history(ids, args.retrieve_num, block)
                    unmapped = 0
                    histories = {c: external_memory.memory_history(ids, c, block)[0]
                                 for c in cutoffs if c != args.retrieve_num}
                    ids = [it["corpus_id"] for it in ids]
                else:
                    history, rounds, unmapped = history_from_external(entry, ids, args.retrieval_unit, args.retrieve_num, args.history_format)
                    histories = {c: history_from_external(entry, ids, args.retrieval_unit, c, args.history_format)[0]
                                 for c in cutoffs if c != args.retrieve_num}
                history, history_tokens, truncated = truncate(history, encoding, context_limit)
                prompt = PROTOCOL["reading"]["templates"][args.reading].format(history, entry["question_date"], entry["question"])
                row.update(turns_stored=0, store_failures=0, retrieved=len(ids), rounds=rounds, unmapped=unmapped,
                           mapped_by_text=0, history_tokens=history_tokens, truncated=truncated, ingest_seconds=0.0,
                           retrieval_ids=ids[: args.retrieve_num])
            else:
                user_id = f"{run_tag}-{qid}"
                id_map, text_map, stored, failures, undated, seconds = ingest(client, entry, user_id, args.index_roles, args.store_workers, args.index_unit)
                ingest_meter.add(stored, seconds, failures)
                results["ingest"] = ingest_meter.as_dict()
                hits = client.search(entry["question"], user_id, "longmemeval")
                row["search_ms"] = client.last_search_ms
                history, rounds, unmapped, unmapped_hits, by_text = history_string(
                    entry, hits, id_map, text_map, args.retrieve_num, args.history_format)
                history, history_tokens, truncated = truncate(history, encoding, context_limit)
                prompt = PROTOCOL["reading"]["templates"][args.reading].format(history, entry["question_date"], entry["question"])
                row.update(turns_stored=stored, store_failures=failures, undated_sessions=undated,
                           retrieved=len(hits), rounds=rounds, unmapped=unmapped, unmapped_hits=unmapped_hits,
                           mapped_by_text=by_text, stored_ids=len(id_map), history_tokens=history_tokens,
                           truncated=truncated, ingest_seconds=round(seconds, 1),
                           ingest_turns_per_second=round(stored / seconds, 2) if seconds else None,
                           hit_keys=hit_keys(hits, id_map, text_map))
                histories = {c: history_string(entry, hits, id_map, text_map, c, args.history_format)[0]
                             for c in cutoffs if c != args.retrieve_num}
            if args.judge_mode == "sufficiency":
                hypothesis, label, judge_text = None, None, None
            else:
                hypothesis = (client._complete([{"role": "user", "content": prompt}]) or "").strip()
                row["reader_tokens_in"] = client.usage.last["prompt_tokens"]
                row["reader_tokens_out"] = client.usage.last["completion_tokens"]
                label, judge_text = judge.judge(entry["question_type"], qid, entry["question"], entry["answer"], hypothesis)
            row.update(hypothesis=hypothesis, label=label, judge_response=judge_text)
            if sufficiency is not None and not args.floor:
                if row["abstention"]:
                    row.update(sufficient=None, sufficiency_response="(abstention question: not judged)")
                else:
                    sufficient, suff_text = sufficiency.judge(entry["question"], entry["answer"], history)
                    row.update(sufficient=sufficient, sufficiency_response=suff_text)
            if not args.floor and len(cutoffs) > 1:
                # The same retrieval read at every other cutoff: a reader+judge pass each, the headline
                # cutoff's result recorded beside them so the curve has every point.
                by_cutoff = {str(args.retrieve_num): {"hypothesis": hypothesis, "label": label,
                                                       "history_tokens": row.get("history_tokens"),
                                                       "sufficient": row.get("sufficient")}}
                for c, history_c in histories.items():
                    history_c, tokens_c, _ = truncate(history_c, encoding, context_limit)
                    prompt_c = PROTOCOL["reading"]["templates"][args.reading].format(history_c, entry["question_date"], entry["question"])
                    if args.judge_mode == "sufficiency":
                        hyp_c, label_c = None, None
                    else:
                        hyp_c = (client._complete([{"role": "user", "content": prompt_c}]) or "").strip()
                        label_c, _ = judge.judge(entry["question_type"], qid, entry["question"], entry["answer"], hyp_c)
                    entry_c = {"hypothesis": hyp_c, "label": label_c, "history_tokens": tokens_c}
                    if sufficiency is not None and not row["abstention"]:
                        entry_c["sufficient"] = sufficiency.judge(entry["question"], entry["answer"], history_c)[0]
                    by_cutoff[str(c)] = entry_c
                row["by_cutoff"] = by_cutoff
            write_prediction(hyp_f, judged_f, row, args.judge_model)
            mark = ("yes" if label else "NO ") if label is not None else ("suf" if row.get("sufficient") else "ins")
            print(f"[{index + 1}/{len(questions)}] {qid} {entry['question_type']:26s} {mark}  "
                  + (f"turns={row['turns_stored']} rounds={row['rounds']} {row['ingest_seconds']}s" if not args.floor else "floor"),
                  flush=True)
        except Exception as exc:  # noqa: BLE001 - one failed question must not take the arm with it
            results["question_failures"] += 1
            row.update(failed=model_ids.redact(exc)[:300], label=None)
            print(f"[{index + 1}/{len(questions)}] {qid} FAILED: {model_ids.redact(exc)[:160]}", flush=True)
        results["rows"].append(row)
        if (index + 1) % args.checkpoint_every == 0:
            checkpoint()

    hyp_f.close()
    judged_f.close()
    if not args.floor and not args.retrieval_from:
        try:
            results["server_config_after"] = client.config()
        except Exception as exc:  # noqa: BLE001
            results["server_config_after"] = {"error": model_ids.redact(exc)}
        bench.close_construction_record(results["construction"], results.get("server_config_after"))
    # The final checkpoint comes after the server's counters are read, so the cost block in the
    # results file carries them and the full ingestion (#79: it used to run before both, and every
    # live result carried null ingest and server columns beside a filled `ingest` record).
    checkpoint()
    out = os.path.join(args.output_dir, f"results_{COMPETENCY}_{datetime.now(timezone.utc).strftime('%Y%m%d_%H%M%S')}.json")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, default=str)
    try:
        os.remove(partial)
    except OSError:
        pass

    j = results["judged"]
    print(f"\n{COMPETENCY} {arm}: judged accuracy {100 * j['overall']:.2f}  task-averaged {100 * j['task_averaged']:.2f}  "
          f"abstention {100 * (j['abstention'] or 0):.2f} (n={j['n']})")
    for t, acc in j["per_type"].items():
        print(f"  {t:28s} {100 * acc:6.2f}  (n={j['per_type_n'][t]})")
    if results["question_failures"]:
        print(f"\n*** {results['question_failures']} QUESTION(S) FAILED — this arm is not comparable to one that saw none. ***")
    instruments.warn_unfilled(results["cost"])
    for label, counter, pinned in (("READER", results["reader_models_resolved"], args.model),
                                   ("JUDGE", results["judge_models_resolved"], args.judge_model)):
        if counter and set(counter) != {pinned}:
            print(f"\n*** {label} DRIFT: asked for {pinned}, responses named {dict(counter)}. ***")
    if results["ingest"].get("turns_per_second"):
        print(f"ingest: {results['ingest']['turns_stored']} turns in {results['ingest']['seconds']}s "
              f"({results['ingest']['turns_per_second']} turns/s)")
    print(f"saved: {home_paths.display(out)}\nhypotheses (benchmark jsonl): {home_paths.display(hyp_path)}\n"
          f"judged (evaluate_qa.py format): {home_paths.display(judged_path)}")


if __name__ == "__main__":
    main()
