#!/usr/bin/env python3
"""Instruments shared by the judged runners (run_longmemeval.py, run_locomo.py), so a setting means
the same thing on every code path (#76; W1.8 adds the cost and latency columns here).

- `cutoff_plan`: the k values one retrieval is read at (a budget curve from one ingestion).
- `SufficiencyJudge`: does the retrieved context alone contain what the gold answer needs?
- `IngestMeter`, `cost_block`, `judged_cost`, `unfilled_cost_fields`: the cost and latency block, one
  implementation for all three runners (run_memory_bench.py, MemoryAgentBench, uses it too);
  check_cost_block.py drives each runner over a fake run and fails on any field left null.
"""

import collections
import threading
import time


import model_ids
import run_memory_bench as bench


SUFFICIENCY_PROMPT = (
    "Below are excerpts retrieved from a long conversation history between a user and an assistant, "
    "then a question asked later, and the correct answer to it.\n\n"
    "Decide whether the excerpts ALONE contain the information a careful reader needs to produce that "
    "correct answer. Do not use anything you know from outside the excerpts. If the answer requires "
    "combining several excerpts, that counts as contained if every needed piece is present. If a "
    "needed piece is missing, or the excerpts only hint at it, answer no.\n\n"
    "Excerpts:\n{history}\n\nQuestion: {question}\nCorrect answer: {answer}\n\n"
    "Do the excerpts alone contain what is needed to answer correctly? Answer yes or no, then one "
    "sentence naming the excerpt or the missing piece."
)


class SufficiencyJudge:
    """Judges the retrieved context, not the reader's answer: does what was retrieved contain what
    the correct answer needs? (#76; the mem0 suite's retrieval mode is the reference shape, the
    prompt above is ours.) Read beside the answer judge it separates retrieval failures from reader
    failures, which recall@k cannot do because recall counts evidence sessions, not sufficiency."""

    def __init__(self, model):
        self.model = model_ids.ref(model, "--judge-model")
        self.client = model_ids.client(self.model, timeout=bench.OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.response_models = collections.Counter()
        self.retries = 0
        self.usage = Usage()

    def judge(self, question, answer, history):
        prompt = SUFFICIENCY_PROMPT.format(history=history, question=question, answer=answer)
        for attempt in range(bench.OPENAI_ATTEMPTS):
            try:
                response = self.client.chat.completions.create(
                    model=self.model, messages=[{"role": "user", "content": prompt}],
                    n=1, temperature=0, max_tokens=80)
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                self.usage.add(response)
                text = (response.choices[0].message.content or "").strip()
                return text.lower().startswith("yes"), text
            except Exception as exc:  # noqa: BLE001 - transport faults are the point
                self.retries += 1
                if attempt == bench.OPENAI_ATTEMPTS - 1:
                    raise
                wait = 2 ** attempt
                print(f"    [sufficiency] attempt {attempt + 1} failed ({model_ids.redact(exc)}); retrying in {wait}s", flush=True)
                time.sleep(wait)
        raise RuntimeError("unreachable")


def cutoff_plan(retrieve_num, cutoffs):
    """The k values one retrieval is read at: the arm's own k always, plus --cutoffs, ascending and
    unique. Retrieval happens once at the largest; the reader and judge run once per value, so a
    budget curve costs reader calls, never a second ingestion (mem0's suite evaluates 10/20/50/200
    from one retrieval the same way)."""
    plan = {int(retrieve_num)}
    for c in (cutoffs or "").split(","):
        c = c.strip()
        if c:
            if not c.isdigit() or int(c) < 1:
                raise ValueError(f"--cutoffs must be positive integers, got {c!r}")
            plan.add(int(c))
    return sorted(plan)




def sufficiency_metrics(rows, type_key, label_key, exclude=lambda r: False):
    """Sufficiency rate per type and the four-way agreement with the answer judge: sufficient and
    correct, sufficient and wrong (a reader failure), insufficient and correct (a guess or a leak),
    insufficient and wrong (a retrieval failure). `exclude` names the rows the judge does not apply
    to (LongMemEval abstention questions, LoCoMo's adversarial category: there the right behaviour is
    to find nothing, which this judge does not ask about)."""
    by_type = collections.defaultdict(list)
    cells = collections.Counter()
    for r in rows:
        if r.get("sufficient") is None or exclude(r):
            continue
        by_type[str(r[type_key])].append(1 if r["sufficient"] else 0)
        if r.get(label_key) is not None:
            cells[("sufficient" if r["sufficient"] else "insufficient") + "_" + ("correct" if r[label_key] else "wrong")] += 1
    judged = sum(cells.values())
    total = sum(len(v) for v in by_type.values())
    return {
        "metric": "retrieval sufficiency (a judge reads the retrieved context and the gold answer; rows the judge does not apply to excluded)",
        "per_type": {k: sum(v) / len(v) for k, v in sorted(by_type.items())},
        "per_type_n": {k: len(v) for k, v in sorted(by_type.items())},
        "overall": (sum(x for v in by_type.values() for x in v) / total) if total else None,
        "agreement": dict(cells),
        "reader_failure_rate": (cells["sufficient_wrong"] / judged) if judged else None,
        "retrieval_failure_rate": (cells["insufficient_wrong"] / judged) if judged else None,
        "n": judged,
    }


def percentile(values, q):
    """Nearest-rank percentile of a list (q in 0..100); None for an empty list."""
    if not values:
        return None
    ordered = sorted(values)
    k = max(0, min(len(ordered) - 1, int(round(q / 100.0 * (len(ordered) - 1)))))
    return ordered[k]


class Usage:
    """Token and call counting for one hosted role (reader, judge, sufficiency): every chat
    completion's reported usage is added here, and `last` holds the most recent call's so a runner can
    attribute tokens to the question it was answering (W1.8, #79)."""

    def __init__(self):
        self.calls = 0
        self.prompt_tokens = 0
        self.completion_tokens = 0
        self.last = {"prompt_tokens": None, "completion_tokens": None}

    def add(self, response):
        self.calls += 1
        usage = getattr(response, "usage", None)
        prompt = getattr(usage, "prompt_tokens", None) if usage is not None else None
        completion = getattr(usage, "completion_tokens", None) if usage is not None else None
        self.last = {"prompt_tokens": prompt, "completion_tokens": completion}
        if prompt is not None:
            self.prompt_tokens += prompt
        if completion is not None:
            self.completion_tokens += completion

    def as_dict(self):
        return {"calls": self.calls, "prompt_tokens": self.prompt_tokens, "completion_tokens": self.completion_tokens}


class IngestMeter:
    """Ingestion wall time, turns and store rejections, added where the stores actually happen (one
    call per question, conversation or sample, with the wall time of that ingestion), so the run's
    `ingest` record and the cost block's ingest columns are one measurement (#79).

    A runner keeps `results["ingest"] = meter.as_dict()` current after every ingestion, so every
    checkpoint carries the ingestion done so far and a resumed run can seed from it. Before this, the
    runners assigned the record only after their final checkpoint had already computed the cost
    block, and every live result file carried `ingest_wall_s: null` beside a filled `ingest` record.

    `turns_sent` is what the wall time paid for; `turns_stored` excludes the stores the server
    rejected (or that failed in transport), counted in `store_rejections`. `unit` names what one of
    them is, because the runners store different things: a LongMemEval or LoCoMo turn (or a whole
    session with --index-unit session), a MemoryAgentBench chunk, a BEAM exchange pair or message,
    a message appended to a working-memory session. Safe to add to from several worker threads
    (wall seconds then sum per-question ingestion times, as the per-question rows do)."""

    def __init__(self, unit, prior=None):
        if not unit:
            raise ValueError("an IngestMeter names what one ingested unit is")
        prior = prior or {}
        self.unit = unit
        self.turns_sent = int(prior.get("turns_sent", prior.get("turns_stored")) or 0)
        self.seconds = float(prior.get("seconds") or 0.0)
        self.store_rejections = int(prior.get("store_rejections") or 0)
        self._lock = threading.Lock()

    @classmethod
    def from_rows(cls, unit, rows, turns_key, seconds_key, rejections_key):
        """Seeds from per-question rows, for a checkpoint written before the meter existed (its
        `ingest` record is empty)."""
        meter = cls(unit)
        for r in rows:
            meter.add(r.get(turns_key) or 0, r.get(seconds_key) or 0.0, r.get(rejections_key) or 0)
        return meter

    def add(self, turns_sent, seconds, rejections=0):
        with self._lock:
            self.turns_sent += int(turns_sent)
            self.seconds += float(seconds)
            self.store_rejections += int(rejections)

    def as_dict(self):
        with self._lock:
            return {"unit": self.unit, "turns_sent": self.turns_sent, "turns_stored": self.turns_sent - self.store_rejections,
                    "store_rejections": self.store_rejections, "seconds": round(self.seconds, 3),
                    "turns_per_second": round(self.turns_sent / self.seconds, 2) if self.seconds else None}


# The fields a run that never touches the memory server (a floor arm, or an external system's
# retrieval read from a file) cannot fill: it neither searches nor ingests, and has no server to ask.
SERVER_COST_FIELDS = ("search_ms", "ingest_wall_s", "ingest_turns", "store_rejections", "server_hosted_calls")
COST_FIELDS = ("hosted_calls", "hosted_calls_by_role", "tokens_by_role", "reader_tokens_in_mean") + SERVER_COST_FIELDS


def check_excused(excused):
    """`excused` maps a cost field to the reason the arm cannot fill it; a field without a reason, or
    a name that is not a cost field, is refused -- an excuse nobody can read is a silent null."""
    if not isinstance(excused, dict):
        raise ValueError(f"excused must map each field to its reason, got {excused!r}")
    for key, reason in excused.items():
        if key not in COST_FIELDS:
            raise ValueError(f"{key!r} is not a cost field")
        if not isinstance(reason, str) or not reason.strip():
            raise ValueError(f"the excused field {key!r} needs its reason")
    return dict(sorted(excused.items()))


def unfilled_cost_fields(cost, excused=()):
    """The cost fields left null (or empty) in a block, minus those `excused` by name. A field that
    silently stays null reads as "this cost nothing" when the truth is "this was never measured"
    (WORKING-AGREEMENT.md, observable toggles), so a runner records and prints this list, and
    check_cost_block.py fails on it."""
    missing = []
    for key in COST_FIELDS:
        if key in excused:
            continue
        value = (cost or {}).get(key)
        if key == "search_ms":
            value = (value or {}).get("p50") if isinstance(value, dict) else None
        empty_measured_calls = (cost or {}).get("execution_version") in (2, 3) and key in (
            "hosted_calls", "hosted_calls_by_role")
        if value is None or (value == {} and not empty_measured_calls):
            missing.append(key)
    if (cost or {}).get("execution_version") in (2, 3) and "server_hosted_calls" not in excused:
        if (any(value is None for value in cost.get("server_calls", {}).values())
                or cost.get("server_execution_unknown")):
            missing.append("server_calls")
    return missing


def _merge_prior(prior, merged, by_role, tokens):
    """A resumed run's block counts the hosted calls of every process that contributed, read from
    the checkpoint's own block (which already includes its own prior, if it was resumed too)."""
    merged.update(prior.get("hosted_calls") or {})
    for role, calls in (prior.get("hosted_calls_by_role") or {}).items():
        by_role[role] = by_role.get(role, 0) + (calls or 0)
    for role, usage in (prior.get("tokens_by_role") or {}).items():
        mine = tokens.setdefault(role, {"calls": 0, "prompt_tokens": 0, "completion_tokens": 0})
        for k in mine:
            mine[k] += usage.get(k) or 0


def server_execution_calls(config):
    """Keep absent counters unmeasured; a configured-off stage has measured zero calls."""
    config = config or {}
    out = {"server_calls": {}, "server_hosted_calls": {}, "server_local_calls": {},
           "server_replay_calls": {}, "server_execution_unknown": []}
    for role in ("facts", "rerank", "summarizer"):
        key, route = role + "Calls", config.get(role + "Route", "")
        value = config.get(key)
        off = route.endswith(" (off)")
        if off:
            value = "0"
        elif value in (None, ""):
            value = None
        elif not str(value).isdigit():
            raise ValueError("invalid server call count for " + role)
        out["server_calls"][key] = value
        location = ("hosted" if route == "hosted" else
                    "local" if route.startswith(("modeljars/", "record modeljars/")) else
                    "replay" if route.startswith("replay modeljars/") else None)
        if not off and location is None:
            out["server_execution_unknown"].append(role)
        for name in ("hosted", "local", "replay"):
            out["server_" + name + "_calls"][key] = (
                "0" if off else value if location == name else "0" if location else None)
    return out


def record_probe(owner, response):
    """Count preflight responses exactly once, including their reported token usage."""
    owner.usage.add(response)
    owner.response_models[getattr(response, "model", None) or "(unreported)"] += 1
    owner.preflight_calls = getattr(owner, "preflight_calls", 0) + 1


def execution_calls(roles, response_models, providers, prior=None, preflight=None):
    """Classify by the configured endpoint, never by a response model's display name."""
    if set(providers) != set(roles) or set(response_models) != set(roles):
        raise ValueError("every measured role needs its execution provider")
    if any(provider not in ("local", "openai") for provider in providers.values()):
        raise ValueError("unknown execution provider")
    if prior and prior.get("execution_version") != 3:
        raise ValueError("cannot resume legacy cost accounting without execution provenance")
    out = {"execution_version": 3, "providers_by_role": dict(providers)}
    preflight = preflight or {}
    out["preflight_calls_by_role"] = {
        role: preflight.get(role, 0) + ((prior or {}).get("preflight_calls_by_role", {}).get(role, 0))
        for role in roles}
    for location in ("hosted", "local"):
        counts = collections.Counter()
        by_role = {}
        for role, usage in roles.items():
            if sum(response_models[role].values()) != usage.calls:
                raise ValueError("resolved model counts differ from measured calls for " + role)
            included = (providers[role] == "local") == (location == "local")
            by_role[role] = usage.calls if included else 0
            if included:
                counts.update(response_models[role])
        if prior:
            if prior.get("providers_by_role") != providers:
                raise ValueError("execution providers changed across resume")
            counts.update(prior.get(location + "_calls") or {})
            for role, count in (prior.get(location + "_calls_by_role") or {}).items():
                by_role[role] = by_role.get(role, 0) + count
        out[location + "_calls"] = dict(counts)
        out[location + "_calls_by_role"] = by_role
    return out


def cost_block(roles, response_models, search_ms, rows, ingest=None, store_rejections=None, server_after=None,
               prior=None, excused=None, providers=None, preflight=None):
    """The cost and latency columns that stand beside every accuracy row (W1.8, #79), one shape for
    every runner: hosted calls by resolved model id and by role, tokens by role, the reader's mean
    prompt tokens per question (the budget), search latency p50/p95 over the run's queries, ingest
    wall time and turns sent, store rejections, and the server's own hosted-call counters read back
    from /config after the run (extraction, reranking, summarising).

    `roles` maps role name -> Usage; `response_models` maps role -> Counter of resolved model ids;
    `rows` are the per-question rows, read for `reader_tokens_in`; `ingest` is an IngestMeter's
    record; `prior` is the cost block of the checkpoint a resumed run continued from. The server's
    counters are cumulative since the server started, so on a resumed run whose server restarted
    they cover the second half only. `unfilled` names every field still null, minus `excused` (field
    -> the reason the arm cannot fill it, recorded beside it as `excused`); `ingest_unit` names what
    one ingested unit is."""
    excused = check_excused(excused or {})
    reader_tokens = [r["reader_tokens_in"] for r in rows if r.get("reader_tokens_in") is not None]
    merged = collections.Counter()
    for counter in response_models.values():
        merged.update(counter)
    by_role = {role: usage.calls for role, usage in roles.items()}
    tokens = {role: usage.as_dict() for role, usage in roles.items()}
    if prior:
        _merge_prior(prior, merged, by_role, tokens)
    server_calls = None
    if server_after and "error" not in server_after:
        server_calls = {k: server_after.get(k) for k in ("factsCalls", "rerankCalls", "summarizerCalls")
                        if server_after.get(k) not in (None, "")} or None
    ingest = ingest or {}
    if store_rejections is None:
        store_rejections = ingest.get("store_rejections")
    block = {
        "hosted_calls": dict(merged),
        "hosted_calls_by_role": by_role,
        "tokens_by_role": tokens,
        "reader_tokens_in_mean": round(sum(reader_tokens) / len(reader_tokens), 1) if reader_tokens else None,
        "reader_tokens_in_n": len(reader_tokens),
        "search_ms": {"p50": percentile(search_ms, 50), "p95": percentile(search_ms, 95), "n": len(search_ms),
                      "mean": round(sum(search_ms) / len(search_ms), 1) if search_ms else None},
        "ingest_wall_s": ingest.get("seconds"),
        "ingest_turns": ingest.get("turns_sent", ingest.get("turns_stored")),
        "ingest_unit": ingest.get("unit"),
        "store_rejections": store_rejections,
        "server_hosted_calls": server_calls,
    }
    if providers is not None:
        block.update(execution_calls(roles, response_models, providers, prior, preflight))
        block.update(server_execution_calls(server_after))
    block["excused"] = excused
    block["unfilled"] = unfilled_cost_fields(block, excused)
    return block


def judged_cost(results, client, judge, sufficiency, ingest, prior=None, excused=None):
    """The cost block of a judged runner (run_longmemeval.py, run_locomo.py): reader, judge and,
    when it ran, the sufficiency judge; search latency from the rows (one search per question, so a
    resumed run's latencies survive in its kept rows); the rows' reader tokens; the meter's
    ingestion; the server's counters once `server_config_after` is recorded; and the checkpoint's
    block when the run was resumed."""
    roles = {"reader": client.usage}
    models = {"reader": client.response_models}
    providers = {"reader": client.model.provider}
    preflight = {"reader": getattr(client, "preflight_calls", 0)}
    if judge is not None:
        roles["judge"], models["judge"] = judge.usage, judge.response_models
        providers["judge"] = judge.model.provider
        preflight["judge"] = getattr(judge, "preflight_calls", 0)
    if sufficiency is not None:
        roles["sufficiency"], models["sufficiency"] = sufficiency.usage, sufficiency.response_models
        providers["sufficiency"] = sufficiency.model.provider
    rows = results["rows"]
    return cost_block(roles, models, [r["search_ms"] for r in rows if r.get("search_ms") is not None], rows,
                      ingest=ingest.as_dict(), server_after=results.get("server_config_after"),
                      prior=prior, excused=excused, providers=providers,
                      preflight=preflight)


def runner_excused(no_server, no_reader, no_server_reason="the arm never uses the memory server (a floor arm, "
                                                            "or another system's retrieval read from a file): "
                                                            "nothing is ingested or searched, and no server is asked"):
    """What an arm is excused from filling, each with its reason: the server's fields when it never
    used the server, the reader's tokens when no reader ran (a sufficiency-only arm)."""
    excused = {}
    if no_server:
        excused.update({k: no_server_reason for k in SERVER_COST_FIELDS})
    if no_reader:
        excused["reader_tokens_in_mean"] = "sufficiency-only arm: no reader call is made"
    return excused


def warn_unfilled(cost):
    """Says aloud, at the end of a run, which cost fields stayed null."""
    if cost.get("unfilled"):
        print(f"\n*** COST FIELDS UNFILLED: {', '.join(cost['unfilled'])} -- the cost block has no value for "
              "them; they were not measured, they are not zero. ***", flush=True)
