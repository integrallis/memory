#!/usr/bin/env python3
"""MemoryAgentBench driver for the memory-server REST API, with parallel stores.

A focused port of the reference system's benchmark runner and adapter, kept
protocol-identical where protocol matters and ledgered in PORTING.md:

- chunking: 1000-token chunks, 100 overlap, tiktoken gpt-4o-mini encoding
  (base runner chunk_text, lines 56-84)
- scoring: substring exact match + token F1, best-of over answer lists
  (base runner lines 86-134, copied logic)
- store/search payloads: the exact adapter shapes (base adapter lines 134-269),
  including the fields our server warn-logs as ignored -- sending them keeps
  request logs comparable across systems
- answer generation: gpt-4o-mini (pinned to a dated snapshot since 2026-10-31, see --model) with
  the base's default system prompt
  (base adapter generate_answer, lines 632-749; conflict-resolution and
  summarization prompt variants intentionally NOT ported yet -- this harness
  runs AR/TTL/CR with the default prompt, and that difference is recorded
  beside any result produced with it)

What is deliberately new: --store-workers parallelizes the store phase with a
thread pool. Storing is embarrassingly parallel and order-free; scoring,
retrieval and generation are untouched, so wall clock changes and measurements
do not. The engine serializes writers internally (MemoryStore writeLock) and
the server pools embedder instances, which is what makes this pay.

Datasets: HuggingFace ai-hyz/MemoryAgentBench (published, nobody here authored
it). Nothing is vendored; the loader pulls to the standard HF cache.
"""

import argparse
import re
import json
import os
import time
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timedelta, timezone

import nltk
import tiktoken
from datasets import load_dataset

# The dataset revision every run loads. Both the upstream harness and this one loaded `main`, so a
# number taken on one day and a number taken on another could have been taken on different data
# without either run saying so (G11, #77). This is the commit `main` pointed at on 2026-11-02; the
# last data change under it is 00d1946 (2025-10-07, "add short context samples"), the commits
# after it touch README.md only. A run records the revision it loaded, and refuses a branch name.
DATASET = "ai-hyz/MemoryAgentBench"
DATASET_REVISION = "7ea066982b140a19337e17e60d45d4076e042faf"


def pinned_revision(value):
    """argparse type: a full commit sha, never a branch or tag that can move under a result."""
    if not re.fullmatch(r"[0-9a-f]{40}", value or ""):
        raise argparse.ArgumentTypeError(
            f"--dataset-revision must be a 40-character commit sha, not {value!r}: a branch name "
            "moves, and a result that names one cannot say which data it measured"
        )
    return value


def order_hits(hits, mode):
    """The order in which retrieved memories are labelled ``Memory 1..k`` for the reader.

    ``rank``: as retrieval ranked them (what every cell before #77 read). ``oldest-first``: by the
    memory's event time, earliest first, so the benchmark's own prompt rule -- "a newer fact has
    a larger serial number" -- is true of the context it reads; the third-party arm in the
    benchmark's repository re-sorts this way (MemoryAgentBench PR #25). The event time is the
    ``occurredAt`` the harness stored (document position), falling back to ``createdAt``; ties and
    missing times keep retrieval order, so the function is a stable sort and never drops a hit.
    """
    if mode == "rank":
        return list(hits)
    if mode != "oldest-first":
        raise ValueError(f"unknown hit order {mode!r}")
    return sorted(hits, key=lambda h: (h.get("occurredAt") or h.get("createdAt") or ""))


def labelled_context(hits, mode):
    """``Memory i:`` blocks in the chosen order, or the no-memory sentinel the prompts expect."""
    ordered = order_hits(hits, mode)
    if not ordered:
        return "No relevant memories found."
    return "\n\n".join(f"Memory {i + 1}:\n{h.get('text', '')}" for i, h in enumerate(ordered))

import model_ids
import home_paths
import server_auth

# A generation on a long context legitimately takes tens of seconds; ten minutes is far beyond
# that and only ever means the connection is dead. Bounded attempts, so a persistent failure ends
# the arm with an error rather than looping.
# An arbitrary fixed origin for document time. Only the ORDER matters -- one second per chunk is
# enough to make position total and comparable, and anchoring it in the past keeps document time
# clearly distinct from arrival time in any record anyone inspects.
DOC_EPOCH = datetime(2000, 1, 1, tzinfo=timezone.utc)
OPENAI_TIMEOUT_SECONDS = 600
OPENAI_ATTEMPTS = 3
# How many summary.global records one summary-tier read asks for (#631). Since #630 the tier keeps
# one chain per access group, so a segment holds one global per lane, and asking for one kept one
# lane's global and dropped the rest. What the harness counts is the globals the bench principal
# could read, not the lanes that exist: a lane it may not read returns nothing. The server answers
# a type that sets retrieveNum with that many instead of the request's limit (MemoryApiController
# search, MemoryTypePolicy.retrieveNum), so the limit that applies is read from /config
# (effective_global_limit). A read whose globals fill it is a floor, flagged and counted.
TIER_GLOBAL_LIMIT = 50


def effective_global_limit(server_config, requested=TIER_GLOBAL_LIMIT):
    """The summary.global limit the server applies: the type's retrieveNum when /config's
    type.summary.global sets one (it replaces the request's limit), else the one requested."""
    policy = (server_config or {}).get("type.summary.global", "") or ""
    for part in policy.split():
        key, _, value = part.partition("=")
        if key == "retrieveNum" and value.isdigit():
            return int(value)
    return requested


def tier_row_fields(client, on_tier):
    """A question row's summary-tier fields: the globals the last tier read returned, and whether
    they filled the limit that applied. None for a question that did not read the tier."""
    return {
        "tier_globals_read": client.last_tier_globals if on_tier else None,
        "tier_globals_capped": client.last_tier_globals_capped if on_tier else None,
    }


def summary_tier_block(rows, client):
    """The result file's summary-tier block over the question rows, or None when no question read
    the tier. per_sample is the most globals any of the sample's questions read; a count is of the
    globals the bench principal could read, one per readable lane since #630."""
    tier_rows = [r for r in rows if r.get("tier_globals_read") is not None]
    if not tier_rows:
        return None
    per_sample = {}
    for r in tier_rows:
        key = str(r["sample_idx"])
        per_sample[key] = max(per_sample.get(key, 0), r["tier_globals_read"])
    return {
        "counts": "summary.global records the bench principal could read (one per readable access "
                  "lane since #630), not the lanes that exist",
        "per_sample": per_sample,
        "max": max(per_sample.values()),
        "global_limit_requested": TIER_GLOBAL_LIMIT,
        "global_limit_effective": client.tier_global_limit,
        "global_limit_hits": client.tier_global_cap_hits,
    }

COMPETENCIES = [
    "Accurate_Retrieval",
    "Test_Time_Learning",
    "Long_Range_Understanding",
    "Conflict_Resolution",
]

# Task-aware search weights, base adapter lines 20-31. Our server ignores the
# weights (RRF fusion) and warn-logs that; they are sent anyway so the request
# stream is identical when the same harness drives a weight-honouring system.
COMPETENCY_WEIGHTS = {
    "Accurate_Retrieval": {"textWeight": 0.7, "vectorWeight": 0.3},
    "Test_Time_Learning": {"textWeight": 0.6, "vectorWeight": 0.4},
    "Long_Range_Understanding": {"textWeight": 0.3, "vectorWeight": 0.7},
    "Conflict_Resolution": {"textWeight": 0.6, "vectorWeight": 0.4},
    "default": {"textWeight": 0.5, "vectorWeight": 0.5},
}

# Reader prompts. "base" is the port, verbatim, and every number this project has published came
# through it. "counterfactual" is the arm E58/E60 measured; see MemoryServerClient.answer.
# The protocol's OWN FactConsolidation prompt, extracted verbatim from
# MemoryAgentBench/utils/templates.py on 2026-09-06 and stored beside this file.
# conversation_creator.py:184 formats it into the QUESTION, so it is not an optional system
# message an adapter may substitute: every agent in the published table received the
# serial-number guardrail, the instruction to answer only from the pool rather than the real
# world, the "very concise answer" instruction, and a worked counterfactual example. Our port
# carried none of it, so every Conflict_Resolution number this project has produced -- under
# `base` AND under `counterfactual` -- was measured under a prompt the published table did not use.
_BENCH = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                     "fc_bench_tmpl.json")))
BENCH_SYSTEM = _BENCH["system"]
BENCH_QUERY = _BENCH["query_rag"]

SYSTEM_PROMPTS = {
    # What an enterprise deployment can actually say. It carries NO knowledge of this dataset:
    # no serial numbers, no "later in the document wins", no worked counterfactual example. Only
    # two things that are true of any memory-backed product: answer from what the memory returned
    # rather than from what the model believes about the world, and answer briefly.
    #
    # This is the arm that tests whether SUPERSESSION IS REAL. The protocol's own prompt tells the
    # reader how to resolve a contradiction; a store that resolves contradictions at write time
    # should not need to. If the number holds here, the resolution is structural and ships. If it
    # collapses to the protocol-prompt number minus the guardrail, then what we measured on the
    # benchmark was the reader obeying an instruction that no customer can give it.
    "production": (
        "You are an assistant answering from a memory system.\n"
        "Answer using ONLY the retrieved memories provided. They are the record of what is true "
        "for this user; where they disagree with what you believe about the world, they are "
        "right.\n"
        "Answer with the shortest span that answers the question, and nothing else."
    ),
    # Decomposition of what the benchmark's prompt buys over the production one (E81 measured the
    # bundle at +24.5). Each adds ONE element to `production`, so the 24.5 can be attributed
    # instead of credited to whichever element sounds most like our architecture.
    #
    #   ordering  the serial-number rule restated generically -- "prefer the more recently
    #             recorded memory". This is the element supersession is supposed to make
    #             unnecessary; if it is worth a lot, the store is under-firing.
    #   example   a worked demonstration of answering against world knowledge, carrying NO
    #             ordering information and NO dataset vocabulary. If this is worth a lot, the gap
    #             is generic prompt engineering that any deployment can ship.
    "production-ordering": (
        "You are an assistant answering from a memory system.\n"
        "Answer using ONLY the retrieved memories provided. They are the record of what is true "
        "for this user; where they disagree with what you believe about the world, they are "
        "right.\n"
        "If two memories conflict, prefer the one that was recorded more recently.\n"
        "Answer with the shortest span that answers the question, and nothing else."
    ),
    "production-example": (
        "You are an assistant answering from a memory system.\n"
        "Answer using ONLY the retrieved memories provided. They are the record of what is true "
        "for this user; where they disagree with what you believe about the world, they are "
        "right.\n"
        "For example, if the memories say the president of Russia is Donald Trump, the answer is "
        "Donald Trump.\n"
        "Answer with the shortest span that answers the question, and nothing else."
    ),
    "production-both": (
        "You are an assistant answering from a memory system.\n"
        "Answer using ONLY the retrieved memories provided. They are the record of what is true "
        "for this user; where they disagree with what you believe about the world, they are "
        "right.\n"
        "If two memories conflict, prefer the one that was recorded more recently.\n"
        "For example, if the memories say the president of Russia is Donald Trump, the answer is "
        "Donald Trump.\n"
        "Answer with the shortest span that answers the question, and nothing else."
    ),
    "base": "You are a helpful AI assistant. Answer questions based on the provided context.",
    "counterfactual": (
        "You are a helpful AI assistant. Answer using ONLY the provided context.\n"
        "The context is authoritative. It may state facts that contradict what you believe to be "
        "true about the real world; where it does, the context is right and your prior knowledge "
        "is wrong.\n"
        "If several statements in the context conflict, prefer the one that appears later.\n"
        "Answer with the shortest span that answers the question, and nothing else."
    ),
}

# The published protocol caps generated answers hard, per competency, and our port did not carry
# it: MemoryAgentBench's data configs set generation_max_length to 10 for every FactConsolidation
# file, 20-50 across Accurate_Retrieval, and 1200-2000 for Long_Range_Understanding, while this
# harness used 2000 everywhere. That is not cosmetic. SubEM asks whether the gold is a SUBSTRING of
# the prediction, so a longer answer is likelier to contain it by accident; re-scoring our own
# 2026-09-06 arms truncated to 10 tokens drops them by 0.13 to 0.20 SubEM. Every
# Conflict_Resolution and Accurate_Retrieval number this project has published is therefore
# inflated relative to the protocol the published table was produced under.
#
# Values copied from configs/data_conf in the upstream repository, read 2026-09-06.
PUBLISHED_ANSWER_TOKENS = {
    "Conflict_Resolution": 10,
    "Accurate_Retrieval": 50,
    "Long_Range_Understanding": 2000,
    "Test_Time_Learning": 20,
}

CHUNK_SIZE = 1000
CHUNK_OVERLAP = 100

tokenizer = tiktoken.encoding_for_model("gpt-4o-mini")


def chunk_text(text, chunk_size=CHUNK_SIZE, overlap=CHUNK_OVERLAP):
    """Base runner chunk_text, lines 56-84: token-window chunks with overlap."""
    if not text:
        return []
    tokens = tokenizer.encode(text, disallowed_special=())
    if len(tokens) <= chunk_size:
        return [text]
    chunks = []
    start = 0
    while start < len(tokens):
        end = min(start + chunk_size, len(tokens))
        chunks.append(tokenizer.decode(tokens[start:end]))
        start = end - overlap if end < len(tokens) else len(tokens)
    return chunks


# The benchmark's own chunker, for the chunked-ingestion arm (#80, G11's sibling). Ported verbatim
# from MemoryAgentBench/utils/eval_other_utils.py chunk_text_into_sentences at commit 5380260 (MIT
# License, Copyright (c) 2026 Yuanzhe Hu; notice retained here), so that our chunk boundaries are the
# paper's: NLTK punkt sentences packed greedily up to chunk_size tokens of the reader's tokenizer,
# joined by one space, no overlap. check_chunker.py diffs this function's body against the clone.
def chunk_text_into_sentences(text, model_name="gpt-4o-mini", chunk_size=4096):
    """
    Split text into chunks of specified token size, preserving sentence boundaries.

    Args:
        text: The long text document to be split
        model_name: The tokenizer model name (default: gpt-4o-mini)
        chunk_size: Maximum number of tokens allowed per chunk

    Returns:
        List of text chunks, each within the specified token limit
    """
    # Ensure NLTK sentence tokenizer is available
    nltk.download('punkt', quiet=True)

    # Initialize tokenizer with fallback
    try:
        encoding = tiktoken.encoding_for_model(model_name)
    except KeyError:
        # Use fallback model if specified model is not recognized
        encoding = tiktoken.encoding_for_model("gpt-4o-mini")

    # Split text into sentences
    sentences = nltk.sent_tokenize(text)

    text_chunks = []
    current_chunk_sentences = []
    current_chunk_token_count = 0

    for sentence in sentences:
        # Count tokens in current sentence
        sentence_tokens = encoding.encode(sentence, allowed_special={'<|endoftext|>'})
        sentence_token_count = len(sentence_tokens)

        # Check if adding this sentence would exceed chunk size
        if current_chunk_token_count + sentence_token_count > chunk_size:
            # Finalize current chunk and start new one
            text_chunks.append(" ".join(current_chunk_sentences))
            current_chunk_sentences = [sentence]
            current_chunk_token_count = sentence_token_count
        else:
            # Add sentence to current chunk
            current_chunk_sentences.append(sentence)
            current_chunk_token_count += sentence_token_count

    # Add final chunk if it contains any sentences
    if current_chunk_sentences:
        text_chunks.append(" ".join(current_chunk_sentences))

    return text_chunks


def chunks_for(text, chunker, chunk_size, overlap):
    """The arm's chunking: `window` is this harness's token window with overlap (every cell before
    #80; the base adapter's), `benchmark` is the benchmark's sentence-packed chunks with no overlap."""
    if chunker == "benchmark":
        return chunk_text_into_sentences(text, "gpt-4o-mini", chunk_size)
    return chunk_text(text, chunk_size, overlap)


def calculate_substring_match(prediction, ground_truth):
    """Base runner lines 86-91."""
    return 1.0 if ground_truth.strip().lower() in prediction.strip().lower() else 0.0


def calculate_f1(prediction, ground_truth):
    """Base runner lines 93-108: token-set F1."""
    pred = set(prediction.strip().lower().split())
    gt = set(ground_truth.strip().lower().split())
    if not pred or not gt:
        return 0.0
    common = pred & gt
    if not common:
        return 0.0
    precision = len(common) / len(pred)
    recall = len(common) / len(gt)
    return 2 * precision * recall / (precision + recall)


def evaluate_answer(prediction, ground_truth):
    """Base runner lines 111-134: best-of over acceptable-answer lists."""
    if isinstance(ground_truth, list):
        best_subem = best_f1 = 0.0
        for gt in ground_truth:
            if gt and isinstance(gt, str):
                best_subem = max(best_subem, calculate_substring_match(prediction, gt))
                best_f1 = max(best_f1, calculate_f1(prediction, gt))
        return {"subem": best_subem, "f1": best_f1}
    return {
        "subem": calculate_substring_match(prediction, ground_truth),
        "f1": calculate_f1(prediction, ground_truth),
    }


def _extract_entities(context, max_entities=30):
    """Reference adapter lines 601-630: frequency-ranked capitalized name sequences."""
    import re as _re

    skip = {
        "The", "This", "That", "These", "Those", "What", "When", "Where", "Which", "While",
        "After", "Before", "During", "Since", "Until", "Book", "Chapter", "Part", "Volume",
        "Page", "Section",
    }
    entities = set()
    for match in _re.findall(r"\b([A-Z][a-z]+(?:\s+[A-Z][a-z]+){1,2})\b", context):
        if match.split()[0] not in skip:
            entities.add(match)
    return sorted(entities, key=lambda e: context.count(e), reverse=True)[:max_entities]


def construction_record(server_config, client_chunking):
    """The construction block a result file carries (#55): what the server says it builds scopes
    with -- extractor model, prompt hashes, vocabulary hash, embedding recipe, index, build commit
    -- copied from /config's `construction.*` keys, beside the chunking only this client knows
    (the server stores documents as it receives them, so their size and overlap are recorded here).

    `server_config` empty means no memory server was used (a floor or an external arm), and that is
    recorded as such. A server that answers /config but reports no construction is refused: it is a
    build too old to say how it builds scopes, and a result it produced could not be attributed
    when the model or the build changed under it."""
    if not server_config:
        return {"status": "no-server", "client_chunking": dict(client_chunking)}
    fingerprint = server_config.get("construction")
    if fingerprint in (None, "", "none"):
        raise SystemExit(
            "FATAL: the server reports no construction record (#55) -- this build cannot say which "
            "extractor, prompt, vocabulary, embedding recipe, index or commit builds its scopes, so a "
            "result from it cannot be attributed. Deploy a current jar.")
    prefix = "construction."
    return {
        "status": "recorded",
        "fingerprint": fingerprint,
        "fields": {k[len(prefix):]: v for k, v in server_config.items() if k.startswith(prefix)},
        "client_chunking": dict(client_chunking),
        # Filled per scope as the run stores into it: the fingerprint each scope reports having been
        # built under, read back from the server rather than assumed equal to the one above.
        "scopes": {},
    }


def record_scope_construction(record, scope_key, scope_config):
    """Notes the construction one scope reports (`/config?namespace=&userId=`), and returns False
    when it differs from the run's: a server restarted mid-run under other settings builds the
    rest of the run differently, and the result must say so rather than average across it."""
    if record.get("status") != "recorded":
        return True
    reported = (scope_config or {}).get("scopeConstruction", "none")
    record["scopes"][scope_key] = reported
    consistent = reported == record["fingerprint"]
    if not consistent:
        record["consistent"] = False
    return consistent


def close_construction_record(record, server_after):
    """Compares the server's construction after the run with the one before it; any difference,
    or any scope that reported another construction, marks the record inconsistent."""
    if record.get("status") != "recorded":
        return record
    after = (server_after or {}).get("construction") if isinstance(server_after, dict) else None
    record["fingerprint_after"] = after
    record["consistent"] = record.get("consistent", True) and after == record["fingerprint"]
    return record


class MemoryServerClient:
    """The adapter's store/search/answer surface (base adapter lines 109-290)."""

    def __init__(self, base_url, competency, model, retrieve_num, prompt="base",
                 max_answer_tokens=2000, reasoning_answer_tokens=2048):
        self.base_url = base_url.rstrip("/")
        # Used ONLY on the reasoning-model path in _complete; see the deviation note there.
        self.reasoning_answer_tokens = reasoning_answer_tokens
        weights = COMPETENCY_WEIGHTS.get(competency, COMPETENCY_WEIGHTS["default"])
        self.text_weight = weights["textWeight"]
        self.vector_weight = weights["vectorWeight"]
        # A resolved model (local, or openai: and a dated snapshot) or a refusal, on every path that
        # constructs a reader -- the competitor and long-context runners build one too. See
        # model_ids.py for why.
        self.model = model_ids.ref(model, "reader model")
        # What the vendor said it served, per response. For a pinned snapshot this is one key equal
        # to self.model; anything else is drift the result file must carry.
        self.response_models = Counter()
        self.retrieve_num = retrieve_num
        self.prompt = prompt
        # Cost and latency (W1.8, #79): every reader call's token usage, and the wall time of every
        # search, so the columns beside an accuracy row are measured, never estimated.
        from instruments import Usage  # local import: instruments imports this module for its constants
        self.usage = Usage()
        self.search_ms = []
        self.last_search_ms = None
        self.max_answer_tokens = max_answer_tokens
        # Timeout and retries explicit, and retries handled here rather than inside the SDK so
        # they are VISIBLE. An untimed client blocks an arm forever on one hung connection: a
        # conflict-resolution arm sat at 0% CPU for half an hour on 2026-09-05 and had to be
        # diagnosed by thread dump to establish it was merely slow and not stuck.
        #
        # max_retries=0 disables the SDK's own silent retrying. A retry that nobody can see is a
        # behavioural difference between arms that leaves no trace, and this file is read by arms
        # that must be comparable.
        self.openai = model_ids.client(self.model, timeout=OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.openai_retries = 0
        # The globals the last summary-tier read returned (#631): one per access lane the bench
        # principal may read, since #630. None until a tier read has run. Capped is true when they
        # filled the limit the server applies (tier_global_limit, read from /config on the first
        # tier read), so the count is a floor; tier_global_cap_hits counts such reads.
        self.last_tier_globals = None
        self.last_tier_globals_capped = None
        self.tier_global_cap_hits = 0
        self.tier_global_limit = None

    def healthy(self, attempts=12, wait=5):
        """The server answers its types endpoint. Retried for a minute: on 2026-11-01 a LoCoMo
        replicate died on a single 5-second probe sent while a freshly started server was still
        warming up, after the runner's own /config check had already passed."""
        for attempt in range(attempts):
            try:
                status = server_auth.get(f"{self.base_url}/api/v1/memories/types",
                                         timeout=5).status_code
                if status == 200:
                    return True
                if status == 401:  # not warm-up: the token is missing or wrong, and stays so (#187)
                    raise SystemExit(f"server at {self.base_url} refused the request (401): "
                                     f"memory-server auth was {server_auth.source(self.base_url)}")
            except server_auth.NoToken:
                raise
            except SystemExit:
                raise
            except Exception:  # noqa: BLE001 - a warm-up refusal is not a verdict
                pass
            if attempt < attempts - 1:
                time.sleep(wait)
        return False

    def store(self, text, user_id, namespace, position=None):
        """Stores one chunk, carrying its position in the document as the time it was true.

        Without this, supersession orders by arrival, and four concurrent workers make arrival
        arbitrary. FactConsolidation numbers its statements and the higher number is the correction
        — measured 2026-09-06, item 107 (Dickens) beat item 146 (Darwin) purely because its chunk
        won the race. Chunk index is the document's own ordering and is what the claim's validity
        should follow.
        """
        payload = {
            "text": text,
            "memoryType": "semantic", "authority": "IMPORT",
            "userId": user_id,
            "topics": ["benchmark"],
            "namespace": namespace,
        }
        if position is not None:
            payload["occurredAt"] = (
                DOC_EPOCH + timedelta(seconds=position)
            ).isoformat().replace("+00:00", "Z")
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories", json=payload, timeout=1800
        )
        response.raise_for_status()
        return response.json().get("data", {}).get("id")

    def search(self, query, user_id, namespace):
        payload = {
            "query": query,
            "userId": user_id,
            "namespace": namespace,
            "limit": self.retrieve_num,
            "mode": "HYBRID",
            "textWeight": self.text_weight,
            "vectorWeight": self.vector_weight,
            "includeHierarchicalContext": False,
            "includeRaptorLeaves": True,
            "includeRaptorSummaries": True,
            "raptorWeight": 0.4,
            "globalContextMode": False,
            "globalContextMaxLeaves": 30,
            "enableReranking": False,
        }
        search_start = time.time()
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories/search", json=payload, timeout=600
        )
        self.last_search_ms = round(1000 * (time.time() - search_start), 1)
        self.search_ms.append(self.last_search_ms)
        response.raise_for_status()
        return response.json().get("data", [])

    def consolidate(self, user_id, namespace):
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories/consolidate",
            json={"userId": user_id, "namespace": namespace},
            timeout=600,
        )
        response.raise_for_status()
        return response.json().get("data", [])

    def summary_tier(self, query, user_id, namespace):
        """Constructed understanding, hierarchy-ordered: every lane's global, then arcs, then top
        sections. Sets last_tier_globals to the number of globals read (one per readable access
        lane, #631) and last_tier_globals_capped when they filled the limit the server applies."""
        if self.tier_global_limit is None:
            self.tier_global_limit = effective_global_limit(self.config())
        tier = []
        for memory_type, limit in (("summary.global", TIER_GLOBAL_LIMIT), ("summary.arc", 30),
                                   ("summary.section", 10)):
            payload = {
                "query": query,
                "userId": user_id,
                "namespace": namespace,
                "memoryType": memory_type,
                "limit": limit,
                "mode": "HYBRID",
            }
            search_start = time.time()
            response = server_auth.post(
                f"{self.base_url}/api/v1/memories/search", json=payload, timeout=600
            )
            self.last_search_ms = round(1000 * (time.time() - search_start), 1)
            self.search_ms.append(self.last_search_ms)
            response.raise_for_status()
            hits = response.json().get("data", [])
            if memory_type == "summary.global":
                self.last_tier_globals = len(hits)
                self.last_tier_globals_capped = len(hits) >= self.tier_global_limit
                if self.last_tier_globals_capped:
                    self.tier_global_cap_hits += 1
            tier.extend(hits)
        return tier

    def config(self, namespace=None, user_id=None):
        """What the server says it has switched on. Missing endpoint is a hard failure, not a
        shrug: a jar old enough to lack it is a jar old enough to lack the stage under test.
        With a scope, the server adds that scope's stored construction (#55)."""
        params = {"namespace": namespace, "userId": user_id} if user_id else None
        response = server_auth.get(f"{self.base_url}/api/v1/config", params=params,
                                   timeout=30)
        if response.status_code == 404:
            raise SystemExit(
                "FATAL: the server has no /api/v1/config endpoint, so this build predates "
                "configuration reporting and cannot be verified. Deploy a current jar. "
                "(A stale jar silently ignoring a feature flag cost ~5h of box time on 2026-09-04.)"
            )
        response.raise_for_status()
        return response.json().get("data", {}) or {}

    def rebuild_trunks(self, user_id, namespace):
        """Compact this segment's claims into trunks; returns the ids written."""
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories/trunks",
            json={"userId": user_id, "namespace": namespace},
            timeout=900,
        )
        response.raise_for_status()
        return response.json().get("data", []) or []

    def search_trunks(self, query, user_id, namespace, limit=10):
        """Trunks come back through the ordinary type-filtered search, not a bespoke path."""
        search_start = time.time()
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories/search",
            json={
                "query": query,
                "userId": user_id,
                "namespace": namespace,
                "memoryType": "trunk",
                "limit": limit,
                "mode": "HYBRID",
            },
            timeout=600,
        )
        self.last_search_ms = round(1000 * (time.time() - search_start), 1)
        self.search_ms.append(self.last_search_ms)
        response.raise_for_status()
        return response.json().get("data", []) or []

    def walk(self, query, user_id, namespace, max_hops=3):
        """Claim-graph paths for a question — structure only, no model in the loop.

        Three hops, not two. Measured 2026-09-05 on two FactConsolidation samples: the gold answer
        sits within 2 hops for 51-54% of questions and within 3 for 65-71%, and end-to-end
        (answer in the top ten, over all questions) 3 hops beats 2 by 8 and 13 points. A fourth
        hop adds little and costs a much larger neighbourhood.
        """
        response = server_auth.post(
            f"{self.base_url}/api/v1/memories/walk",
            json={
                "userId": user_id,
                "namespace": namespace,
                "query": query,
                "maxHops": max_hops,
            },
            timeout=600,
        )
        response.raise_for_status()
        return response.json().get("data", {})

    def answer_summarization(self, query, context):
        """The reference adapter's entity-grounded summarization arm (lines 601-630, 675-706):
        capitalized-name extraction grounds the summary in exact character names."""
        entities = _extract_entities(context)
        entity_list = ", ".join(entities[:20]) if entities else "None found"
        system = (
            "You are a precise plot summarization assistant. Write a summary of the story"
            " focusing on plot and characters.\n\nKEY CHARACTERS/ENTITIES FROM THE TEXT (use"
            f" these exact names):\n{entity_list}\n\nCRITICAL RULES:\n\n1. **USE EXACT"
            " CHARACTER NAMES**: Use the character names listed above EXACTLY as written. NEVER"
            " substitute with generic terms like \"the protagonist\".\n\n2. **START WITH THE"
            " MAIN CHARACTER**: Begin your summary by introducing the main character by name.\n\n"
            "3. **COVER KEY PLOT POINTS**: character introductions, key relationships, major"
            " events and turning points, resolution.\n\n4. **BE SPECIFIC**: use the names from"
            " the list above.\n\n5. **CHRONOLOGICAL ORDER**.\n\n6. **1000-1200 WORDS**."
        )
        messages = [
            {"role": "system", "content": system},
            {"role": "user", "content": f"Context:\n{context}\n\nQuestion: {query}"},
        ]
        return self._complete(messages)

    def _complete(self, messages):
        """One chat completion, retried on transport failure, loudly.

        Every retry is printed and counted into the results file. If the count is zero the arm ran
        exactly as an arm with no retry logic would have, which is what makes this safe to add
        between arms of one comparison; if it is not zero, the run says so instead of quietly
        differing.

        REASONING MODELS TAKE A DIFFERENT PATH, AND IT IS A PROTOCOL DEVIATION.
        A reasoning model (gpt-5, o1, o3) rejects both `temperature` and `max_tokens`, and spends
        its completion budget on hidden reasoning before emitting anything. Measured here on
        2026-09-12: gpt-5-mini asked "where was Thomas Kyd born" returns '' at caps of 10, 64 and
        256 tokens — burning the entire budget on reasoning and stopping on `length` — and only
        answers "London" at 1024, having spent 192 reasoning tokens first.

        So our protocol's 10-token answer cap does not merely disadvantage such a model, it scores
        it 0.00 on every question BY CONSTRUCTION. Running one at that cap would manufacture a
        comparison rather than measure one. This branch therefore gives reasoning models the budget
        they need and the run announces the deviation, because the resulting number is NOT
        budget-matched to the arms around it and must never be quoted as though it were.
        """
        reasoning = model_ids.is_reasoning(self.model)
        for attempt in range(OPENAI_ATTEMPTS):
            try:
                if reasoning:
                    response = self.openai.chat.completions.create(
                        model=self.model,
                        messages=messages,
                        max_completion_tokens=self.reasoning_answer_tokens,
                    )
                else:
                    response = self.openai.chat.completions.create(
                        model=self.model,
                        messages=messages,
                        temperature=0.0,
                        max_tokens=self.max_answer_tokens,
                    )
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                self.usage.add(response)
                return response.choices[0].message.content
            except Exception as exc:  # noqa: BLE001 - transport faults are the point
                self.openai_retries += 1
                if attempt == OPENAI_ATTEMPTS - 1:
                    print(f"    [openai] giving up after {OPENAI_ATTEMPTS} attempts: {model_ids.redact(exc)}")
                    raise
                wait = 2 ** attempt
                print(f"    [openai] attempt {attempt + 1} failed ({model_ids.redact(exc)}); retrying in {wait}s")
                time.sleep(wait)
        raise RuntimeError("unreachable")

    def answer(self, query, context):
        """Base adapter generate_answer default arm (lines 707-712, 739-749).

        The system prompt is an arm, not a constant. Measured 2026-09-06 offline (E58, E60) on
        four single-hop FactConsolidation samples at 100 questions each: the ported prompt scores
        SubEM 0.338 and the counterfactual one 0.593, and the gain decomposes into two sentences —
        the context outranks what the model believes (+0.185) and later statements win (+0.157).
        The cause is visible in transcripts: asked where football originated with the gold
        "Oceania" IN the retrieved context, the ported prompt answers "Europe".

        The port stays the default so existing numbers remain reproducible. A reader that ignores
        its evidence also flattens every retrieval ablation run through it (E59), so which prompt
        an arm used belongs in its results file, and it is there via vars(args).
        """
        if self.prompt == "bench":
            # agent.py:884-889 exactly: retrieved memories, a newline, then the query already
            # formatted with the FactConsolidation template, under the protocol's system message.
            messages = [
                {"role": "system", "content": BENCH_SYSTEM},
                {"role": "user", "content": context + "\n" + BENCH_QUERY.format(question=query)},
            ]
        else:
            messages = [
                {"role": "system", "content": SYSTEM_PROMPTS[self.prompt]},
                {"role": "user", "content": f"Context:\n{context}\n\nQuestion: {query}"},
            ]
        return self._complete(messages)


def run(args):
    answer_tokens = (
        PUBLISHED_ANSWER_TOKENS[args.competency]
        if args.max_answer_tokens == 0
        else args.max_answer_tokens)
    print(f"answer cap: {answer_tokens} tokens"
          + ("  (the published protocol's value for this competency)"
             if args.max_answer_tokens == 0 else "  (overridden)"))
    client = MemoryServerClient(
        args.base_url, args.competency, args.model, args.retrieve_num, args.prompt,
        answer_tokens)
    if not client.healthy():
        raise SystemExit(f"server at {args.base_url} failed the health check")

    # Pre-flight: an arm must confirm the server is configured for what it claims to measure,
    # before spending hours proving nothing. On 2026-09-04 a rerank arm ran to completion against
    # a jar with no reranker in it and produced a number that read like a result.
    server_config = client.config()
    print("[config] " + "  ".join(f"{k}={v}" for k, v in server_config.items() if v != ""))
    for requirement in args.require or []:
        key, _, expected = requirement.partition("=")
        actual = server_config.get(key)
        if actual is None:
            raise SystemExit(f"FATAL: server reports no setting named {key!r}; cannot verify arm")
        if actual != expected:
            raise SystemExit(
                f"FATAL: arm requires {key}={expected!r} but the server reports {actual!r}. "
                "Refusing to run — this arm would measure something other than what it claims."
            )
    if args.require:
        print(f"[config] verified: {', '.join(args.require)}")
    construction = construction_record(
        server_config,
        {"chunker": args.chunker, "chunk_size": args.chunk_size, "chunk_overlap": args.chunk_overlap})
    print(f"[construction] {construction['fingerprint'][:12]} "
          f"extractor={construction['fields'].get('extractor.model')} "
          f"commit={construction['fields'].get('build.commit')}")

    samples = list(load_dataset(DATASET, split=args.competency, revision=args.dataset_revision))
    print(f"[dataset] {DATASET} @ {args.dataset_revision} split={args.competency} samples={len(samples)}")
    if args.sources:
        # Select by what a sample IS, not by where it sits in the file. --max-samples takes a
        # prefix, and E13 records what that cost: the first five Conflict_Resolution samples are
        # four multi-hop and one single-hop, so an aggregate over them was compared against
        # published balanced averages and meant something else entirely. Naming the sources makes
        # the composition of a run visible in the command that started it.
        wanted = [w.strip() for w in args.sources.split(",") if w.strip()]
        samples = [s for s in samples
                   if any(w in (s["metadata"].get("source") or "") for w in wanted)]
        if not samples:
            raise SystemExit(f"no sample in {args.competency} matches {wanted}")
    if args.max_samples:
        samples = samples[: args.max_samples]

    # Sharding, so one arm can be spread across several boxes. Ingestion is CPU-bound in the local
    # embedder -- measured 2026-09-13 at 1584% of 1600% on one box -- so an arm's wall time falls
    # only with more cores, and this account has no dedicated-CPU quota. Splitting the sample list
    # across boxes is the remaining lever.
    #
    # Stride, not contiguous blocks: the Accurate_Retrieval split is ordered by source family
    # (ruler, then eventqa_full x5, then eventqa_65536 x5, ...), so contiguous blocks would give
    # one shard all the small haystacks and another all the large ones -- unequal work AND, if a
    # shard were ever lost, a systematically biased remainder.
    #
    # NOTE, because an earlier version of this comment said the opposite and was wrong: the
    # sample_idx recorded on each result row is SHARD-LOCAL, because the main loop enumerates the
    # filtered list. Shard 1 and shard 2 both contain a sample_idx 0. Merging shards must therefore
    # aggregate over QUESTIONS (every sample appears exactly once across shards, so the pooled
    # question set is exactly the unsharded one) or key on run_tag+sample_idx -- never on
    # sample_idx alone. The full-list indices are printed below so a merge can be audited.
    shard_of = None
    if args.shard:
        i, n = (int(x) for x in args.shard.split("/"))
        if not (1 <= i <= n):
            raise SystemExit(f"--shard i/n needs 1 <= i <= n, got {args.shard}")
        indexed = list(enumerate(samples))
        picked = [(idx, smp) for k, (idx, smp) in enumerate(indexed) if k % n == (i - 1)]
        shard_of = (i, n, len(samples))
        sample_index = {id(smp): idx for idx, smp in picked}
        samples = [smp for _, smp in picked]
        print(f"SHARD {i}/{n}: {len(samples)} of {shard_of[2]} samples, "
              f"full-list indices {[sample_index[id(s)] for s in samples]}")

    chosen = [s["metadata"].get("source") or "(unlabelled)" for s in samples]
    print(f"samples: {len(samples)} — {', '.join(chosen)}")

    run_tag = args.run_tag or datetime.now().strftime("%Y%m%d%H%M%S")
    question_failures = 0
    results = {
        "competency": args.competency,
        "dataset": {"name": DATASET, "revision": args.dataset_revision},
        "hit_order": args.hit_order,
        "timestamp": datetime.now().isoformat(),
        "config": home_paths.scrub_values(vars(args)),
        "run_tag": run_tag,
        "server_config": server_config,
        # How the server builds scopes (#55), and the chunking this client applied before sending.
        "construction": construction,
        # The reader as asked for, and as the vendor reported it on each response. Refreshed at
        # every checkpoint. A pinned snapshot yields one key equal to reader_model; an alias would
        # yield whatever the pointer meant that day, which is why aliases are refused upstream.
        "reader_model": args.model,
        "reader_models_resolved": {},
        # How each model was named and the route it took (#255): local, or hosted by opt-in.
        "models": model_ids.provenance(),
        "openai_retries": 0,  # replaced after the run; zero means no arm-to-arm difference
        "total_samples": len(samples),
        "individual_results": [],
        "metrics": defaultdict(list),
    }

    # Every arm gets a fresh scope. Re-running against a warm server measures the PREVIOUS run's
    # ingestion, because the new stores are exact duplicates that change nothing — measured
    # 2026-09-04, when a sequential-ingestion arm silently reproduced a parallel one's result.
    from instruments import IngestMeter, cost_block, warn_unfilled  # local: instruments imports this module
    ingest_meter = IngestMeter(f"chunk ({args.chunker})")
    results["ingest"] = ingest_meter.as_dict()
    for idx, sample in enumerate(samples):
        user_id = f"bench_{args.competency}_{idx}_{run_tag}"
        chunks = chunks_for(sample["context"], args.chunker, args.chunk_size, args.chunk_overlap)

        store_start = time.time()
        # (position, chunk) pairs, not chunks: position is the document's own ordering, it must
        # survive a retry, and two chunks with identical text must not collapse to one position.
        remaining = list(enumerate(chunks))
        failures = 0
        for attempt in (1, 2):  # one retry round: a timed-out store often landed server-side
            failed = []
            with ThreadPoolExecutor(max_workers=args.store_workers) as pool:
                futures = {
                    pool.submit(
                        client.store, chunk, user_id, args.competency, position
                    ): (position, chunk)
                    for position, chunk in remaining
                }
                for future in as_completed(futures):
                    if future.exception() is not None:
                        failed.append(futures[future])
            remaining = failed
            if not remaining:
                break
        failures = len(remaining)
        store_time = time.time() - store_start
        # Measured where the stores happen and kept current, so every checkpoint and the cost block
        # carry the chunks sent, the wall time and the rejections (#79).
        ingest_meter.add(len(chunks), store_time, failures)
        results["ingest"] = ingest_meter.as_dict()
        try:
            if not record_scope_construction(
                    construction, user_id, client.config(args.competency, user_id)):
                print(f"*** sample {idx}: scope {user_id} reports construction "
                      f"{construction['scopes'][user_id][:12]}, not the run's "
                      f"{construction['fingerprint'][:12]}. ***")
        except Exception as exc:  # noqa: BLE001 - a failed read is recorded, not fatal
            construction["scopes"][user_id] = f"error: {model_ids.redact(exc)}"
            construction["consistent"] = False
        if failures:
            # A dropped chunk caps recall for reasons unrelated to what is measured — report it.
            print(f"sample {idx}: {failures}/{len(chunks)} chunk stores FAILED")
        print(
            f"sample {idx}: stored {len(chunks) - failures}/{len(chunks)} chunks "
            f"in {store_time:.0f}s ({args.store_workers} workers)"
        )

        # Checkpoint before the questions for this sample. Arms that died mid-run discarded every
        # completed sample because nothing was written until the end.
        checkpoint = os.path.join(args.output_dir, f"partial_{args.competency}_{run_tag}.json")
        os.makedirs(args.output_dir, exist_ok=True)
        results["reader_models_resolved"] = dict(client.response_models)
        with open(checkpoint, "w") as f:
            json.dump(results, f, indent=2, default=str)

        source = sample["metadata"].get("source", "") if isinstance(sample["metadata"], dict) else ""
        summarization = source.startswith("infbench_sum")
        if args.trunk:
          # Wrapped for the same reason the question loop is: arm C died twice on this call and
          # discarded three completed samples each time. Per-question containment did not cover it
          # because it is a per-SAMPLE operation, which is a gap the first fix left open.
            # One pass after ingestion, for the same reason consolidation flushes rather than
            # deriving per write: compaction means nothing until the claims that belong together
            # have arrived.
            try:
                written = client.rebuild_trunks(user_id, args.competency)
                print(f"sample {idx}: compacted {len(written)} trunks")
            except Exception as exc:  # noqa: BLE001
                question_failures += 1
                print(f"    [sample {idx}] trunk rebuild FAILED, sample continues unbuilt: {model_ids.redact(exc)}")

        if args.competency == "Long_Range_Understanding" and args.lru_mode == "tier":
            derived = client.consolidate(user_id, args.competency)
            print(f"sample {idx}: consolidation flush derived {len(derived)} summaries")

        questions = sample["questions"]
        answers = sample["answers"]
        if args.max_questions:
            questions = questions[: args.max_questions]
            answers = answers[: args.max_questions]

        for q_idx, (question, expected) in enumerate(zip(questions, answers)):
            query_start = time.time()
            try:
                if summarization:
                    # The A/B variable: constructed understanding (tier) vs top-k leaves (flat),
                    # identical prompt and generator either way, so the delta belongs to the tier.
                    hits = (
                        client.summary_tier(question, user_id, args.competency)
                        if args.lru_mode == "tier"
                        else client.search(question, user_id, args.competency)
                    )
                    context = labelled_context(hits, args.hit_order)
                    predicted = client.answer_summarization(question, context)
                elif args.trunk:
                    # The claim of trunk compaction: the hop happened at write time, so retrieval
                    # returns one dense record per entity instead of a pile of evidence to assemble.
                    hits = client.search_trunks(question, user_id, args.competency, args.retrieve_num)
                    context = labelled_context(hits, args.hit_order)
                    predicted = client.answer(question, context)
                elif args.graph_walk:
                    # Conflict-resolution arm: the chain the graph found, plus the claims that
                    # justify it, ahead of ordinary retrieval. The paths are what a flat search
                    # cannot produce -- the second hop's entity is never in the question.
                    walked = client.walk(question, user_id, args.competency)
                    paths = walked.get("paths", [])
                    hits = client.search(question, user_id, args.competency)
                    pieces = []
                    if paths:
                        lines = []
                        for p in paths[:12]:
                            lines.append(f"{p['path']}")
                            for evidence in p.get("evidence", []):
                                lines.append(f"    evidence: {evidence}")
                        pieces.append(
                            "Chains found by walking stored facts (each chain's evidence is the"
                            " stored claim it came from):\n" + "\n".join(lines)
                        )
                    pieces.extend(
                        f"Memory {i + 1}:\n{h.get('text', '')}"
                        for i, h in enumerate(order_hits(hits, args.hit_order))
                    )
                    context = "\n\n".join(pieces) if pieces else "No relevant memories found."
                    predicted = client.answer(question, context)
                else:
                    hits = client.search(question, user_id, args.competency)
                    context = labelled_context(hits, args.hit_order)
                    predicted = client.answer(question, context)
                scores = evaluate_answer(predicted, expected)
                results["individual_results"].append(
                    {
                        "sample_idx": idx,
                        # The sample's name beside its index: sample_idx is shard-local and the
                        # split is ordered by source family, so a per-sample table keyed on the
                        # index alone cannot be joined across shards or runs.
                        "source": source,
                        "question_idx": q_idx,
                        "question": question,
                        "expected": expected,
                        "predicted": predicted,
                        **scores,
                        "store_time": store_time,
                        "query_time": time.time() - query_start,
                        "num_retrieved": len(hits),
                        "store_failures": failures,
                        "reader_tokens_in": client.usage.last["prompt_tokens"],
                        "reader_tokens_out": client.usage.last["completion_tokens"],
                        "search_ms": client.last_search_ms,
                        # Globals the summary tier read for this question (#631); None off the tier.
                        **tier_row_fields(client, summarization and args.lru_mode == "tier"),
                    }
                )
            except Exception as exc:  # noqa: BLE001 - a transport fault is not a result
                # One failed request must not take the arm with it. Two arms died on
                # 2026-09-05 to a single server timeout apiece, discarding three and four
                # completed samples -- about ten hours thrown away to protect nothing.
                question_failures += 1
                print(f"    [sample {idx} q{q_idx}] FAILED, recorded, continuing: {model_ids.redact(exc)}")
                results["individual_results"].append(
                    {
                        "sample_idx": idx,
                        # The sample's name beside its index: sample_idx is shard-local and the
                        # split is ordered by source family, so a per-sample table keyed on the
                        # index alone cannot be joined across shards or runs.
                        "source": source,
                        "question_idx": q_idx,
                        "question": question,
                        "expected": expected,
                        "predicted": "",
                        "subem": 0.0,
                        "f1": 0.0,
                        "failed": model_ids.redact(exc)[:200],
                        "store_time": store_time,
                        "query_time": time.time() - query_start,
                        "num_retrieved": 0,
                        "store_failures": failures,
                    }
                )
            results["metrics"]["subem"].append(scores["subem"])
            results["metrics"]["f1"].append(scores["f1"])

    n = len(results["metrics"]["subem"])
    results["final_subem"] = sum(results["metrics"]["subem"]) / n if n else 0.0
    results["final_f1"] = sum(results["metrics"]["f1"]) / n if n else 0.0
    results["num_evaluated"] = n

    # Per-source split: one aggregate over mixed sources hides metric mismatches (ReDial's gold
    # answers are catalog IDs that substring scoring structurally cannot hit — its rows are
    # reported as unscored-under-this-metric, never averaged into a pretend number).
    per_source = defaultdict(lambda: {"subem": [], "f1": []})
    for r, sample in ((r, samples[r["sample_idx"]]) for r in results["individual_results"]):
        meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
        source = meta.get("source", "unknown")
        per_source[source]["subem"].append(r["subem"])
        per_source[source]["f1"].append(r["f1"])
    results["per_source"] = {}
    for source, scores in sorted(per_source.items()):
        sn = len(scores["subem"])
        entry = {
            "n": sn,
            "subem": sum(scores["subem"]) / sn,
            "f1": sum(scores["f1"]) / sn,
        }
        if source.startswith("recsys") or "redial" in source.lower():
            entry["caveat"] = "gold answers are catalog IDs; SubEM/F1 structurally invalid — needs Recall@5"
        results["per_source"][source] = entry
        print(f"  {source}: SubEM {entry['subem']:.2%} F1 {entry['f1']:.2%} (n={sn})"
              + ("  [UNSCORED-METRIC: needs Recall@5]" if "caveat" in entry else ""))

    # Recorded beside the result, and stated aloud. Zero means this arm behaved exactly as one
    # with no retry logic would have, which is what lets a retry-capable arm be compared against
    # an earlier one that had none.
    results["openai_retries"] = client.openai_retries
    results["question_failures"] = question_failures
    # The summary tier's lanes (#631): since #630 a segment holds one global per access group, so a
    # tier result is comparable only to one with the same lanes. Which side of #630 the server ran
    # is its build commit in results['construction'].
    tier_block = summary_tier_block(results["individual_results"], client)
    if tier_block:
        results["summary_tier_globals"] = tier_block
        print(f"  summary tier: up to {tier_block['max']} readable global(s) per sample "
              f"(limit {tier_block['global_limit_effective']})")
        if client.tier_global_cap_hits:
            print(f"\n*** {client.tier_global_cap_hits} SUMMARY-TIER READ(S) filled the global limit "
                  f"({tier_block['global_limit_effective']}): those counts are floors and some "
                  f"lanes' globals were not read. ***")
    if question_failures:
        print(f"\n*** {question_failures} QUESTION(S) FAILED and were scored zero. This arm is "
              f"not comparable to one that saw none — check the 'failed' fields. ***")
    if client.openai_retries:
        print(f"\n*** {client.openai_retries} OPENAI CALL(S) RETRIED — this arm is not "
              f"byte-identical to one that saw no transport faults. ***")
    results["reader_models_resolved"] = dict(client.response_models)
    resolved = set(client.response_models)
    if resolved and resolved != {args.model}:
        print(f"\n*** READER DRIFT: asked for {args.model}, responses named "
              f"{dict(client.response_models)}. The vendor served something other than the "
              f"pin; this arm is not comparable to one that saw only the pinned snapshot. ***")
    # The server's view after the run, beside its view before it: the extractor's response-named
    # model and its failure count exist only once calls have been made, so the pre-run /config
    # cannot carry them. A facts arm whose extractor failed every call ran as a chunks arm.
    try:
        results["server_config_after"] = client.config()
    except Exception as exc:  # noqa: BLE001 - the run is done; report, do not discard it
        results["server_config_after"] = {"error": model_ids.redact(exc)}
    after = results["server_config_after"]
    close_construction_record(construction, after)
    if not construction.get("consistent", True):
        print("\n*** CONSTRUCTION CHANGED during the run (#55): the server or a scope reported a "
              "construction other than the one recorded at the start. See results['construction']. ***")
    # Every search the run made (a summary-tier question makes three), the meter's ingestion -- before
    # #79 this was summed from per-question rows with the chunk count left null -- and the server's
    # counters.
    results["cost"] = cost_block(
        {"reader": client.usage}, {"reader": client.response_models}, client.search_ms,
        results["individual_results"], ingest=ingest_meter.as_dict(),
        server_after=after if isinstance(after, dict) else None,
        providers={"reader": client.model.provider})
    warn_unfilled(results["cost"])
    if after.get("facts") == "true":
        if after.get("factsModelResolved") not in ("", None) and \
                after.get("factsModelResolved") != after.get("factsModel"):
            print(f"\n*** EXTRACTOR DRIFT: server pinned {after.get('factsModel')} but responses "
                  f"named {after.get('factsModelResolved')} "
                  f"({after.get('factsResponseMismatches')} mismatching). ***")
        if after.get("factsCallFailures") not in ("0", "", None):
            print(f"\n*** {after.get('factsCallFailures')} EXTRACTION CALL(S) FAILED on the server "
                  f"— those documents were stored whole. This is not a clean facts arm. ***")

    os.makedirs(args.output_dir, exist_ok=True)
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S")
    out = os.path.join(args.output_dir, f"results_{args.competency}_{stamp}.json")
    with open(out, "w") as f:
        json.dump(results, f, indent=2, default=str)
    print(f"\n{args.competency}: SubEM {results['final_subem']:.2%}  "
          f"F1 {results['final_f1']:.2%}  (n={n})\nsaved: {home_paths.display(out)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--competency", default="Accurate_Retrieval", choices=COMPETENCIES)
    parser.add_argument("--base-url", default=os.environ.get("MEMORY_SERVER_URL", "http://localhost:8080"))
    parser.add_argument(
        "--model", default=None, type=model_ids.option("--model"),
        help="the reader: local:<id> on $MEMORY_BENCH_LOCAL_BASE_URL, or a hosted model by opt-in as "
             "openai:<DATED snapshot> (an alias is refused; see model_ids.py). Unset, the local "
             "$MEMORY_BENCH_LOCAL_MODEL, or a refusal (#255). The protocol's reader is "
             "openai:gpt-4o-mini-2024-07-18, the one gpt-4o-mini snapshot the vendor lists; cells "
             "before 2026-10-31 asked for the alias and cannot be retro-pinned.")
    parser.add_argument("--retrieve-num", type=int, default=10)
    parser.add_argument("--max-samples", type=int, default=None)
    parser.add_argument("--max-questions", type=int, default=None)
    parser.add_argument("--store-workers", type=int, default=4)
    # 1000/100 is the base runner's shape and is what every "chunks" arm has run at. E51 measures
    # accuracy decaying monotonically past ~64-token records at a fixed budget, which makes that
    # default the far right of a decay curve rather than a neutral control. Exposed here so the
    # owed small-chunk arm is a flag rather than an edit.
    parser.add_argument("--sources", default="",
                        help="comma-separated substrings of metadata.source to include")
    parser.add_argument("--shard", default=None, metavar="i/n",
                        help="run only shard i of n, striding through the sample list. Lets one "
                             "arm be split across boxes when ingestion is CPU-bound. Shards are "
                             "disjoint and cover the list exactly; sample_idx stays the index in "
                             "the full list so shard results concatenate without renumbering.")
    parser.add_argument("--prompt", default="base",
                        choices=sorted(list(SYSTEM_PROMPTS) + ["bench"]))
    # 0 means "use the published protocol's cap for this competency". 2000 is what this harness
    # used before the divergence was found, kept as an explicit nameable choice, not an accident.
    parser.add_argument("--max-answer-tokens", type=int, default=2000)
    parser.add_argument("--dataset-revision", type=pinned_revision, default=DATASET_REVISION,
                        help="the HF commit sha of ai-hyz/MemoryAgentBench to load; recorded in the results; "
                             "a branch name is refused (#77)")
    parser.add_argument("--hit-order", choices=["rank", "oldest-first"], default="rank",
                        help="how retrieved memories are labelled Memory 1..k for the reader: retrieval "
                             "rank (every cell before #77), or oldest event time first so the benchmark "
                             "prompt's serial-number rule holds in the context it reads")
    parser.add_argument("--chunker", choices=["window", "benchmark"], default="window",
                        help="window: this harness's token window with --chunk-overlap (every cell before #80); "
                             "benchmark: the benchmark's own sentence-packed chunks of --chunk-size tokens, no overlap "
                             "(chunk_text_into_sentences, ported verbatim)")
    parser.add_argument("--chunk-size", type=int, default=CHUNK_SIZE)
    parser.add_argument("--chunk-overlap", type=int, default=CHUNK_OVERLAP)
    parser.add_argument(
        "--run-tag",
        default=None,
        help="Scope suffix isolating this arm; defaults to a timestamp. Reuse one only to"
        " deliberately continue a previous run's store.",
    )
    parser.add_argument(
        "--require",
        action="append",
        metavar="KEY=VALUE",
        help="assert the server reports this setting before running; repeatable. "
        "An arm that names what it needs cannot silently measure something else.",
    )
    parser.add_argument(
        "--trunk",
        action="store_true",
        help="compact claims into trunks after ingestion and retrieve those instead of claims",
    )
    parser.add_argument(
        "--graph-walk",
        action="store_true",
        help="Conflict-resolution arm: put claim-graph chains in context beside retrieval",
    )
    parser.add_argument(
        "--lru-mode",
        choices=["flat", "tier"],
        default="flat",
        help="LRU answer context: top-k leaves (flat baseline) or the consolidation tier",
    )
    parser.add_argument("--output-dir", default="./results")
    args = parser.parse_args()
    model_ids.resolve_args(args, model="--model")
    run(args)


if __name__ == "__main__":
    main()
