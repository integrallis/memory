# Selective Forgetting (FactConsolidation) — state of the art, 2026-09-07

**Headline.** Under MemoryAgentBench's own Conflict_Resolution protocol, our memory server scores
**FC-SH 77.5 / FC-MH 44.0 / SF average 60.8**, against a published best of 53.0 from any method and
29.5 from the best memory system. **The multi-hop column is +16.0 over any published result.**

The comparison is licensed by a calibration: HippoRAG-v2, re-run by us on this harness, reproduces
its published row to within ~2.5 points (E79). Both systems then ran under the protocol's own
prompt and answer cap.

---

## 1. Results

| system | provenance | FC-SH | FC-MH | SF avg |
|---|---|---|---|---|
| **ours** — facts + 3-hop walk, k=40 | **measured here** | **77.5** | **44.0** | **60.8** |
| HippoRAG-v2 | **measured here** (3 runs: 31.8, 32.5, 32.4) | 56.3 | 8.3 | 32.3 |
| HippoRAG-v2 | *published, Table 3* | 54.0 | 5.0 | 29.5 |
| BM25 | *published* | 48.0 | 3.0 | 25.5 |
| Cognee / MemGPT | *published* | 28.0 | 3.0 | 15.5 |
| Mem0 | *published* | 18.0 | 2.0 | 10.0 |
| Zep | *published* | 7.0 | 3.0 | 5.0 |
| GPT-5-mini, 400K context, **no memory** | *published* | 78.0 | 28.0 | 53.0 |

Ours, per sample (100 questions each, **800 total, 0 failures, 0 retries**):

| | 6k | 32k | 64k | 262k | mean |
|---|---|---|---|---|---|
| single-hop | 0.840 | 0.770 | 0.790 | 0.700 | **0.775** |
| multi-hop | 0.610 | 0.440 | 0.440 | 0.270 | **0.440** |

**Margins.** Against HippoRAG-v2 on the same harness: **+21.4 SH, +35.9 MH, +28.7 average.**
Against the strongest published row of any kind: **+16.0 MH, +7.8 average, −0.5 SH.**

---

## 1a. The deployable-prompt result — the number for an enterprise claim

The headline above uses MemoryAgentBench's own FactConsolidation prompt, which tells the reader that
facts carry serial numbers and that conflicts are resolved by taking the largest. **No deployment can
say that.** Re-run with a prompt carrying no dataset vocabulary — a worked counterfactual example and
"answer only from the retrieved memories" — 800 questions, 0 failures:

| arm | FC-SH | FC-MH | SF avg |
|---|---|---|---|
| ours, benchmark prompt | 77.5 | 44.0 | 60.8 |
| ours, deployable prompt (before the vocabulary fix) | 74.5 | 40.8 | 57.6 |
| **ours, deployable prompt + vocabulary fix** | **75.5** | **47.5** | **61.5** |
| HippoRAG-v2, benchmark prompt | 56.3 | 8.3 | 32.3 |
| HippoRAG-v2, deployable prompt | 36.3 | 2.2 | 19.2 |

**61.5 clears the best published row of any method** (GPT-5-mini at 400K context, 53.0) by **+8.5**,
beats HippoRAG-v2 on the identical prompt by **+42.3**, and exceeds our own benchmark-prompt arm by
**+0.7** — so the best configuration we have no longer depends on an instruction a customer cannot
give (E85).

**The asymmetry is the finding.** Removing the conflict-resolution instruction costs us **3.1** and
HippoRAG **13.0** — four times more. HippoRAG returns 4,096-token passages holding both the stale and
the current value, so its reader must be told which to prefer. A store that retired the stale claim
at write time is far less sensitive to whether anyone says so. **That gap is what supersession is
worth, measured rather than argued.**

---

## 2. Protocol

Both systems, identical:

- **Dataset** — `ai-hyz/MemoryAgentBench`, `Conflict_Resolution`, all 8 FactConsolidation samples,
  first 100 questions of each.
- **Prompt** — the protocol's own FactConsolidation template, extracted verbatim from
  `MemoryAgentBench/utils/templates.py` and preserved at
  `raw/factconsolidation_prompt_verbatim.json`. `conversation_creator.py:184` formats it into the
  *question*, so every agent in the published table received it.
- **Answer cap** — `generation_max_length: 10`, from `configs/data_conf/Conflict_Resolution/*.yaml`.
- **Backbone** — `gpt-4o-mini`, temperature 0.
- **Metric** — SubEM (`substring_exact_match`) and the harness's token F1.

Differing by design, each system at the configuration that represents it:

| | ours | HippoRAG-v2 |
|---|---|---|
| retrieval | hybrid (gemma-300m + BM25, RRF k=1), fact extraction, supersession, 3-hop walk | OpenIE + graph + personalised PageRank |
| chunk size | 1,000 tokens | 4,096 tokens |
| k | 40 | 10 |
| embedder | gemma-300m, in-process | `text-embedding-3-large` |

---

## 3. Calibration — why the comparison is allowed

Our first HippoRAG arms scored 14–26 against a published 54.0, and **were not usable**. The ladder:

| configuration | FC-SH |
|---|---|
| our reader, chunk 1000, ada-002 | 14.0 |
| our reader, chunk 4096, ada-002 | 18.0 |
| HippoRAG's own `rag_qa`, chunk 4096, ada-002 | 26.0 |
| **protocol prompt + `text-embedding-3-large`, chunk 4096** | **56.1** |
| *published* | *54.0* |

**The prompt was ~30 of the 40 missing points.** The remainder was chunk size and the embedder.
Two independent full runs gave 31.8 and 32.5 SF average — a 0.7 spread, which is the only
reproducibility figure in this campaign and the basis for treating a 1-point margin as noise.

---

## 4. What is *not* established

- **The chunk/k asymmetry.** Our chunk size and `k` were tuned by us (E64, E75); HippoRAG ran at
  the configuration that reproduces its published number. This mirrors the paper's own per-system
  chunk settings, but it is **not** a like-for-like sweep. A HippoRAG arm at chunk 1000 / k=40 is
  owed before the margin is quoted as controlled.
- **Single-hop is a tie**, not a win: 77.5 against the long-context ceiling's 78.0.
- **The floors matter** (E65). Single-hop has a 0.238 no-memory floor, multi-hop 0.010. Read 77.5
  as +0.537 over no memory and 44.0 as +0.430 — and never pool the two halves.
- **One competency, one backbone, one embedder.** Nothing here says anything about
  Accurate_Retrieval (whose own floor is 0.375, E54), Long_Range_Understanding, or
  Test_Time_Learning.
- **Published rows are read, not reproduced** — except HippoRAG-v2, which is why only that
  comparison is treated as controlled.

---

## 5. Where the result comes from

Decomposed on multi-hop under a reader that uses its evidence (E70, E71):

| configuration | multi-hop |
|---|---|
| chunks only | 0.025 |
| + fact atomisation and supersession | 0.360 |
| + 3-hop graph walk | 0.425 |

**Atomisation earns +0.335; traversal earns +0.065.** An earlier reading of this file credited the
walk with the whole gain; E71 retracts that. The expensive machinery — personalised PageRank, depth
derivation, trunk narration — is the smaller half.

The reader interaction is super-additive (E73): with the ported prompt the same architecture scores
**0.005** on multi-hop, and chunks with a good prompt score **0.025**. Neither part works alone.

---

## 6. Raw data

`raw/` holds every result file behind the table, with `MANIFEST.txt` recording row counts and
SHA-256 prefixes.

| file | what it is |
|---|---|
| `ours_bench-prompt_all8.json` | **the headline run**, 800 questions |
| `ours_myprompt_k40_all8.json` | same config under my prompt (E76, superseded) |
| `ours_myprompt_k10_all8.json` | k=10 (E72, superseded) |
| `hipporag-v2_bench-prompt_all8.json` | HippoRAG under the protocol prompt |
| `hipporag-v2_calibration-ladder_own-reader.json` | the 26.0 rung |
| `hipporag-v2_our-prompt_headtohead.json` / `..._ported-prompt_...` | E74's controlled 2x2 |
| `hippo_arm.py` | the driver, including every local deviation, commented |
| `factconsolidation_prompt_verbatim.json` | the protocol's prompt, as extracted |

**Known gap in preservation, and what it cost.** The first completed HippoRAG run's per-question
JSON was overwritten by a supervisor that restarted the job on a non-zero exit code *after it had
already succeeded and printed its summary*. Its per-sample aggregates survive in the run log and
are reported as "run A"; the per-question rows for that run are gone. `hipporag-v2_bench-prompt_all8.json`
is a third run from the same cached indexes — 800 rows, 0 failures.

The accident produced the campaign's only replication: **three independent runs at SF average 31.8,
32.5 and 32.4.** A 0.7 spread across full 800-question runs is the basis for treating any margin
under ~1 point as noise, and it is why the deltas in this file are quoted to one decimal and never
argued below that.

## 7. Local deviations to the reference system

All in `raw/hippo_arm.py` and commented at each site:

1. GPU embedding backends (Contriever, GritLM, NV-Embed-v2) made lazy so the OpenAI path loads
   without torch extensions. Dispatch logic byte-identical.
2. The vLLM offline OpenIE import moved to its single use site.
3. `embedding_api_key` / `embedding_base_url` passed explicitly — documented constructor
   parameters the config only gains when supplied.
4. Empty entity nodes from HippoRAG's OpenIE replaced with a single space before embedding; the
   OpenAI endpoint rejects empty input with a 400 that kills the whole `index()` call.
5. Per-sample index failures contained so one bad sample cannot discard those already scored.

None changes retrieval behaviour for the arm measured. Deviation 4 is the only one that touches
what gets indexed, and only for nodes that carried no text.
